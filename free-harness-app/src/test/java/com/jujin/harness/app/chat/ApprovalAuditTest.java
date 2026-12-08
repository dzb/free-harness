package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.approval.ApprovalDecision;

import static org.junit.jupiter.api.Assertions.*;

/** 审批审计 JSONL：append-only、参数只存指纹、写失败 fail-open。 */
class ApprovalAuditTest {

    @TempDir
    Path dir;

    private static ChatHitlStore.Pending pending(Map<String, ApprovalDecision> decisions) {
        var calls = List.of(
            new ChatHitlStore.Call("call-1", "memory_write",
                "{\"code\":\"600519\",\"secret\":\"should-not-leak\"}",
                "owner=memory readOnly=false", false, false),
            new ChatHitlStore.Call("call-2", "backfill_data",
                "{\"all\":\"true\",\"since\":\"2020-01-01\"}",
                "高风险操作（必须逐次确认）", false, true));
        return new ChatHitlStore.Pending("sess-1", "b-1", calls, decisions, null, null,
            Instant.now().toString());
    }

    @Test
    void writesFullLifecycleWithoutRawArgs() throws Exception {
        var file = dir.resolve("audit/approvals.jsonl");
        var audit = new ApprovalAudit(file);
        var open = pending(Map.of());
        var decided = new ApprovalDecision(
            com.jujin.harness.agent.approval.ApprovalAction.APPROVE,
            "已确认", true, Map.of("note", "new value"));

        audit.batchOpen("sess-1", "local", "default", open);
        var afterFirst = new ChatHitlStore.Pending("sess-1", "b-1", open.calls(),
            Map.of("call-1", decided), null, null, open.createdAt());
        audit.decision("sess-1", "local", "default", afterFirst, open.calls().get(0),
            decided, false);
        var complete = new ChatHitlStore.Pending("sess-1", "b-1", open.calls(),
            Map.of("call-1", decided, "call-2", ApprovalDecision.skip("这次先不做")),
            null, null, open.createdAt());
        audit.batchComplete("sess-1", "local", "default", complete);

        var lines = Files.readAllLines(file);
        assertEquals(3, lines.size(), "open + decision + complete 各一行");
        var openEvent = JsonUtils.parseObject(lines.get(0));
        var decisionEvent = JsonUtils.parseObject(lines.get(1));
        var completeEvent = JsonUtils.parseObject(lines.get(2));

        assertEquals("batch_open", openEvent.getString("event"));
        assertEquals("b-1", openEvent.getString("batchId"));
        assertEquals(2, openEvent.getArray("calls").size());
        assertNotNull(openEvent.getArray("calls").getObject(0).getString("fingerprint"));

        assertEquals("decision", decisionEvent.getString("event"));
        assertEquals("approve", decisionEvent.getString("action"));
        assertTrue(decisionEvent.getBoolean("remember"));
        assertEquals("已确认", decisionEvent.getString("comment"));
        assertEquals("note", decisionEvent.getArray("modifiedKeys").getString(0));
        assertEquals(1, decisionEvent.getInt("remaining"));

        assertEquals("batch_complete", completeEvent.getString("event"));
        assertEquals(1, completeEvent.getInt("approved"));
        assertEquals(1, completeEvent.getInt("skipped"));
        assertEquals(0, completeEvent.getInt("rejected"));

        String raw = Files.readString(file);
        assertFalse(raw.contains("should-not-leak"), "参数正文绝不落审计");
        assertFalse(raw.contains("600519"), "参数正文绝不落审计");
        assertFalse(raw.contains("new value"), "修正值不落审计，只落键名");
    }

    @Test
    void fingerprintIsStableAcrossKeyOrderAndDiffersByArgs() {
        String a = ApprovalAudit.fingerprint("t", "{\"a\":1,\"b\":2}");
        String b = ApprovalAudit.fingerprint("t", "{\"b\":2,\"a\":1}");
        String c = ApprovalAudit.fingerprint("t", "{\"a\":1,\"b\":3}");
        assertEquals(a, b);
        assertNotEquals(a, c);
        // 非法 JSON 也不能把原文写出去
        assertNotEquals("not-json", ApprovalAudit.fingerprint("t", "not-json"));
    }

    @Test
    void writeFailureDoesNotBreakApprovalFlow() throws Exception {
        var blocker = dir.resolve("not-a-dir");
        Files.writeString(blocker, "x");
        var audit = new ApprovalAudit(blocker.resolve("approvals.jsonl"));
        var p = pending(Map.of());
        assertDoesNotThrow(() -> {
            audit.batchOpen("sess-1", "local", "default", p);
            audit.decision("sess-1", "local", "default", p, p.calls().get(0),
                ApprovalDecision.approve(), false);
            audit.batchComplete("sess-1", "local", "default", p);
        });
    }
}
