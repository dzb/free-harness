package com.jujin.harness.app.chat;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.approval.ApprovalRequest;
import com.jujin.harness.agent.runner.AgentRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 审批服务：模式/记忆、登记、决策、审计、跨会话与清理。 */
class ChatApprovalServiceTest {

    private static final Map<String, Object> RUN = Map.of("market", "CN", "account", "acc-1");

    private ChatHitlStore store;
    private Path auditFile;
    private ChatApprovalService service;

    private void setup(Path dir) {
        store = new ChatHitlStore((Path) null);
        auditFile = dir.resolve("audit").resolve("approvals.jsonl");
        service = new ChatApprovalService(store, new ApprovalAudit(auditFile));
    }

    private static AgentRunner.Suspended suspended(String callId, String tool) {
        return AgentRunner.Suspended.restore(List.of(), List.of(),
            List.of(new ApprovalRequest(callId, tool, "{\"x\":1}", "原因", false, false)),
            "", List.of(), List.of(), false);
    }

    private List<Map<String, Object>> auditEvents() throws Exception {
        if (!Files.isRegularFile(auditFile)) return List.of();
        var out = new java.util.ArrayList<Map<String, Object>>();
        for (String line : Files.readAllLines(auditFile)) {
            if (line.isBlank()) continue;
            var obj = JsonUtils.parseObject(line);
            if (obj != null) out.add(obj.toMap());
        }
        return out;
    }

    @Test
    void defaultModeAndSwitch(@TempDir Path dir) {
        setup(dir);
        assertEquals(ApprovalMode.ASK, service.mode("s1"));
        assertSame(service.scope("s1"), service.scope("s1"), "同一会话同一 scope");

        service.setMode("s1", ApprovalMode.AUTO);
        assertEquals(ApprovalMode.AUTO, service.mode("s1"));
        assertEquals(ApprovalMode.ASK, service.mode("s2"), "会话隔离");

        assertEquals(ApprovalMode.ASK, service.mode(null));
        assertSame(service.scope(null), service.scope(""), "空白会话共用 __default");
    }

    @Test
    void scopeRememberedApprovals(@TempDir Path dir) {
        setup(dir);
        var scope = service.scope("s1");
        assertFalse(scope.isRemembered("watchlist_add", Map.of("code", "600519")));
        assertTrue(scope.remember("watchlist_add", Map.of("code", "600519")));
        assertTrue(scope.isRemembered("watchlist_add", Map.of("code", "600519")));
        assertFalse(scope.isRemembered("watchlist_add", Map.of("code", "000001")),
            "记忆按工具+参数指纹");
    }

    @Test
    void registerListsCardsAndWritesBatchOpen(@TempDir Path dir) throws Exception {
        setup(dir);
        var pending = service.register("s1", suspended("call-1", "backfill_data"), RUN,
            "u1", "acc-1");

        assertNotNull(pending);
        assertTrue(pending.batchId().startsWith("b-"));
        assertEquals(1, service.pending("s1").size());
        assertEquals(1, service.pendingCards("s1"));
        assertSame(pending, service.get("call-1"));
        assertNotNull(service.getBatch(pending.batchId()));
        assertFalse(pending.degraded(), "suspension/run 齐备");

        var events = auditEvents();
        assertEquals(1, events.size());
        assertEquals("batch_open", events.get(0).get("event"));
        assertEquals("s1", events.get(0).get("session"));
        assertEquals("u1", events.get(0).get("user"));
        assertEquals("acc-1", events.get(0).get("account"));
    }

    @Test
    void registerReplacesOldBatchOfSession(@TempDir Path dir) {
        setup(dir);
        var first = service.register("s1", suspended("call-1", "backfill_data"), RUN,
            "u1", null);
        var second = service.register("s1", suspended("call-2", "backfill_data"), RUN,
            "u1", null);

        assertEquals(1, service.pending("s1").size(), "同会话同时只留一批");
        assertNull(service.get("call-1"));
        assertNotNull(service.get("call-2"));
        assertNull(service.getBatch(first.batchId()));
        assertNotNull(service.getBatch(second.batchId()));
    }

    @Test
    void partialThenCompleteDecisionsWithAudit(@TempDir Path dir) throws Exception {
        setup(dir);
        service.register("s1", AgentRunner.Suspended.restore(List.of(), List.of(),
            List.of(new ApprovalRequest("c1", "backfill_data", "{}", "r", false, false),
                new ApprovalRequest("c2", "rebuild_periods", "{}", "r", false, false)),
            "", List.of(), List.of(), false), RUN, "u1", "acc-1");

        var approve = ApprovalDecision.parse("approve");
        var first = service.decide("s1", "c1", approve, "u1", "acc-1");
        assertNotNull(first);
        assertFalse(first.complete());
        assertFalse(first.duplicate());
        assertEquals(1, service.pendingCards("s1"));
        assertEquals(1, first.pending().undecided().size());

        var second = service.decide("s1", "c2", approve, "u1", "acc-1");
        assertNotNull(second);
        assertTrue(second.complete());
        assertTrue(service.pending("s1").isEmpty(), "齐备后原子移除");
        assertNull(service.get("c1"));

        var events = auditEvents().stream().map(e -> e.get("event")).toList();
        assertEquals("batch_open", events.get(0));
        assertEquals(2, events.stream().filter("decision"::equals).count(), "每张卡一条决策审计");
        assertEquals("batch_complete", events.get(events.size() - 1));
    }

    @Test
    void duplicateDecisionIsIdempotentAndNotAuditedTwice(@TempDir Path dir) throws Exception {
        setup(dir);
        // 两张卡：第一张决策后本批仍未齐备，重复提交同一张才是 duplicate（幂等）
        service.register("s1", AgentRunner.Suspended.restore(List.of(), List.of(),
            List.of(new ApprovalRequest("c1", "backfill_data", "{}", "r", false, false),
                new ApprovalRequest("c2", "rebuild_periods", "{}", "r", false, false)),
            "", List.of(), List.of(), false), RUN, "u1", "acc-1");
        var approve = ApprovalDecision.parse("approve");

        assertFalse(service.decide("s1", "c1", approve, "u1", "acc-1").duplicate());
        var duplicate = service.decide("s1", "c1", approve, "u1", "acc-1");
        assertTrue(duplicate.duplicate(), "同卡重复提交幂等");

        long decisions = auditEvents().stream()
            .filter(e -> "decision".equals(e.get("event"))).count();
        assertEquals(1, decisions, "重复决策不重复写审计");
    }

    @Test
    void crossSessionAndUnknownCallsReturnNull(@TempDir Path dir) {
        setup(dir);
        service.register("s1", suspended("c1", "backfill_data"), RUN, "u1", "acc-1");
        var approve = ApprovalDecision.parse("approve");

        assertNull(service.decide("s2", "c1", approve, "u1", "acc-1"), "跨会话拒绝");
        assertNull(service.decide("s1", "missing", approve, "u1", "acc-1"), "未知卡");
        assertNull(service.get("missing"));
        assertNull(service.getBatch("missing"));
        assertEquals(1, service.pendingCards("s1"), "失败决策不改批次");
    }

    @Test
    void removeSessionClearsBatchAndScope(@TempDir Path dir) {
        setup(dir);
        service.setMode("s1", ApprovalMode.AUTO);
        service.register("s1", suspended("c1", "backfill_data"), RUN, "u1", "acc-1");

        service.removeSession("s1");

        assertTrue(service.pending("s1").isEmpty());
        assertNull(service.get("c1"));
        assertEquals(ApprovalMode.ASK, service.mode("s1"), "审批上下文一并清理");
        service.removeSession(null);   // 空操作
    }
}
