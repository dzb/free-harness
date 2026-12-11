package com.jujin.harness.app.chat;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.approval.ApprovalRequest;
import com.jujin.harness.agent.runner.AgentRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B3a 补充契约（开发者 ChatApprovalServiceTest 之外的边界）：
 * 同会话替换/跨会话隔离、complete 后与重复决策的审计行数、审计顺序与参数隐私、
 * degraded 标记、removeSession 清 scope/记忆、过期/损坏挂起单、ChatAgent 公开委托。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ChatApprovalPhaseB3Test {

    private static final Map<String, Object> RUN =
        Map.of("market", "CN", "account", "acc-1", "code", "600519");

    private ChatHitlStore store;
    private Path auditFile;
    private ChatApprovalService service;

    private void setup(Path dir) {
        store = new ChatHitlStore((Path) null);
        auditFile = dir.resolve("audit").resolve("approvals.jsonl");
        service = new ChatApprovalService(store, new ApprovalAudit(auditFile));
    }

    private static AgentRunner.Suspended suspended(String... callIds) {
        var requests = new ArrayList<ApprovalRequest>();
        for (String id : callIds) {
            requests.add(new ApprovalRequest(id, "backfill_data",
                "{\"secret\":\"should-not-leak\",\"code\":\"600519\"}", "原因", false, false));
        }
        return AgentRunner.Suspended.restore(List.of(), List.of(), requests,
            "", List.of(), List.of(), false);
    }

    private List<Map<String, Object>> auditEvents() throws Exception {
        if (!Files.isRegularFile(auditFile)) return List.of();
        var out = new ArrayList<Map<String, Object>>();
        for (String line : Files.readAllLines(auditFile)) {
            if (line.isBlank()) continue;
            var obj = JsonUtils.parseObject(line);
            if (obj != null) out.add(obj.toMap());
        }
        return out;
    }

    @Test
    void replacementIsScopedAndAuditStaysAppendOnly(@TempDir Path dir) throws Exception {
        setup(dir);
        var first = service.register("s1", suspended("c1"), RUN, "u1", "acc-1");
        var other = service.register("s2", suspended("c2"), RUN, "u2", "acc-2");
        var second = service.register("s1", suspended("c3"), RUN, "u1", "acc-1");

        assertNull(service.get("c1"), "旧批 callId 必须 404");
        assertNull(service.getBatch(first.batchId()), "旧批 batchId 必须失效");
        assertNotNull(service.getBatch(second.batchId()));
        assertEquals(1, service.pendingCards("s1"));
        assertNotNull(service.get("c2"), "其它会话不受替换影响");
        assertNotNull(service.getBatch(other.batchId()));
        assertEquals(1, service.pendingCards("s2"));

        var events = auditEvents();
        assertEquals(3, events.size(), "每次 register 一条 batch_open，旧批审计不重写");
        assertTrue(events.stream().allMatch(e -> "batch_open".equals(e.get("event"))));
        assertEquals(List.of("s1", "s2", "s1"), events.stream().map(e -> e.get("session")).toList());
    }

    @Test
    void completeAndDuplicatePathsDoNotReaudit(@TempDir Path dir) throws Exception {
        setup(dir);
        service.register("s1", suspended("c1", "c2"), RUN, "u1", "acc-1");
        var approve = ApprovalDecision.parse("approve");

        var partial = service.decide("s1", "c1", approve, "u1", "acc-1");
        assertFalse(partial.complete());
        assertEquals(1, decisionCount());

        var duplicate = service.decide("s1", "c1", approve, "u1", "acc-1");
        assertTrue(duplicate.duplicate());
        assertEquals(1, decisionCount(), "重复提交不得写第二条 decision");

        var done = service.decide("s1", "c2", approve, "u1", "acc-1");
        assertTrue(done.complete());
        assertTrue(service.pending("s1").isEmpty(), "齐备后必须原子移出");
        assertNull(service.get("c1"));
        assertEquals(2, decisionCount(), "每张卡恰好一条 decision");
        assertEquals(1, completeCount());

        int before = auditEvents().size();
        assertNull(service.decide("s1", "c1", approve, "u1", "acc-1"),
            "已移除的批次再提交只能 404");
        assertEquals(before, auditEvents().size(), "404 路径不得写审计");
    }

    @Test
    void crossSessionDecideLeavesBatchAndAuditUntouched(@TempDir Path dir) throws Exception {
        setup(dir);
        service.register("s1", suspended("c1", "c2"), RUN, "u1", "acc-1");

        assertNull(service.decide("s2", "c1", ApprovalDecision.parse("approve"),
            "u2", "acc-2"));
        assertEquals(2, service.pendingCards("s1"), "失败决策不改批次");
        assertNotNull(service.get("c1"));
        assertEquals(1, auditEvents().size(), "只有 batch_open 一条审计");
    }

    @Test
    void auditOrderAndArgPrivacyArePreserved(@TempDir Path dir) throws Exception {
        setup(dir);
        service.register("s1", suspended("c1"), RUN, "u1", "acc-1");
        var decision = new ApprovalDecision(
            com.jujin.harness.agent.approval.ApprovalAction.APPROVE,
            "已确认", true, Map.of("note", "new value"));
        service.decide("s1", "c1", decision, "u1", "acc-1");

        var events = auditEvents();
        assertEquals(List.of("batch_open", "decision", "batch_complete"),
            events.stream().map(e -> e.get("event")).toList(), "审计顺序稳定");
        var openCall = ((List<?>) events.get(0).get("calls")).get(0);
        @SuppressWarnings("unchecked")
        var call = (Map<String, Object>) openCall;
        assertNotNull(call.get("fingerprint"));

        String raw = Files.readString(auditFile);
        assertFalse(raw.contains("should-not-leak"), "参数原文不得落审计");
        assertFalse(raw.contains("600519"), "参数原文不得落审计");
        assertFalse(raw.contains("new value"), "modifiedArgs 只落键名");
        assertEquals("note", ((List<?>) events.get(1).get("modifiedKeys")).get(0));
        assertEquals(false, events.get(1).get("degraded"), "完整挂起态不是 degraded");
    }

    @Test
    void degradedPendingIsMarkedInAudit(@TempDir Path dir) throws Exception {
        setup(dir);
        var calls = List.of(new ChatHitlStore.Call("c1", "backfill_data",
            "{\"code\":\"600519\"}", "r", false, false));
        // 重启降级态：suspension/run 都丢失
        store.put(new ChatHitlStore.Pending("s1", "b-degraded", calls, Map.of(),
            null, null, Instant.now().toString()));

        var result = service.decide("s1", "c1", ApprovalDecision.parse("approve"),
            "u1", "acc-1");

        assertNotNull(result);
        assertTrue(result.complete());
        var events = auditEvents();
        assertEquals("decision", events.get(0).get("event"));
        assertEquals(true, events.get(0).get("degraded"), "decision 审计必须标 degraded");
        assertEquals(true, events.get(1).get("degraded"), "batch_complete 审计必须标 degraded");
    }

    @Test
    void removeSessionClearsPendingModeAndRememberedOnlyForThatSession(@TempDir Path dir) {
        setup(dir);
        var s1 = service.scope("s1");
        service.setMode("s1", ApprovalMode.AUTO);
        s1.remember("watchlist_add", Map.of("code", "600519"));
        service.register("s1", suspended("c1", "c2"), RUN, "u1", "acc-1");

        var s2 = service.scope("s2");
        service.setMode("s2", ApprovalMode.READONLY);
        s2.remember("watchlist_remove", Map.of("code", "000001"));

        service.removeSession("s1");

        assertTrue(service.pending("s1").isEmpty());
        assertNull(service.get("c1"));
        assertEquals(ApprovalMode.ASK, service.mode("s1"), "默认 scope 重建");
        assertFalse(service.scope("s1").isRemembered("watchlist_add", Map.of("code", "600519")),
            "记忆不得泄漏到重建后的 scope");
        assertEquals(ApprovalMode.READONLY, service.mode("s2"), "其它会话模式不受影响");
        assertTrue(service.scope("s2").isRemembered("watchlist_remove", Map.of("code", "000001")));

        service.removeSession(null);
        service.removeSession("");
    }

    @Test
    void expiredPendingIsInvisibleAndNotAudited(@TempDir Path dir) throws Exception {
        setup(dir);
        var calls = List.of(new ChatHitlStore.Call("c1", "backfill_data", "{}", "r", false, false));
        store.put(new ChatHitlStore.Pending("s1", "b-old", calls, Map.of(), null, null,
            Instant.now().minusMillis(ChatHitlStore.TTL_MS + 60_000).toString()));

        assertTrue(service.pending("s1").isEmpty());
        assertEquals(0, service.pendingCards("s1"));
        assertNull(service.get("c1"));
        assertNull(service.decide("s1", "c1", ApprovalDecision.parse("approve"), "u", null));
        assertFalse(Files.exists(auditFile), "过期路径不得写审计");
    }

    @Test
    void corruptPersistedFileIsIgnoredAndRewritten(@TempDir Path dir) throws Exception {
        var hitlFile = dir.resolve("hitl-pending.json");
        Files.createDirectories(dir);
        Files.writeString(hitlFile, "{not-json");
        var loaded = new ChatHitlStore(hitlFile);
        auditFile = dir.resolve("audit").resolve("approvals.jsonl");
        service = new ChatApprovalService(loaded, new ApprovalAudit(auditFile));

        assertTrue(service.pending("s1").isEmpty(), "损坏文件不得让启动失败");
        var pending = service.register("s1", suspended("c1"), RUN, "u1", null);
        assertNotNull(pending);
        var root = JsonUtils.parseObject(Files.readString(hitlFile));
        assertNotNull(root, "register 后必须重写为合法 JSON");
        assertNotNull(new ChatHitlStore(hitlFile).get("c1"));
    }

    @Test
    void emptyCallsBatchIsNotConsideredComplete(@TempDir Path dir) {
        setup(dir);
        var pending = service.register("s1",
            AgentRunner.Suspended.restore(List.of(), List.of(), List.of(),
                "", List.of(), List.of(), false), RUN, "u1", null);
        assertFalse(pending.complete(), "空 calls 批不得被视为已完成");
        assertEquals(0, service.pendingCards("s1"));
        service.removeSession("s1");
    }

    // ── ChatAgent 公开委托（容器，idle 路径）────────────────────────

    @Test
    void chatAgentApprovalSurfaceDelegatesWithoutRegression(@TempDir Path dir) throws Exception {
        List<String> managed = List.of(
            "harness.app.dir", "harness.data.dir", "harness.config.dir",
            "harness.runtime.dir", "harness.log.dir",
            "freeway.db.url", "freeway.db.username", "freeway.db.password",
            "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
            "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
            "freeway.scheduler.daily.skip", "LLM_API_KEY");
        Map<String, String> previous = new LinkedHashMap<>();
        for (String key : managed) previous.put(key, System.getProperty(key));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("freeway.data.firstboot.skip", "true");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.data.universe.autoseed", "false");
        System.setProperty("freeway.scheduler.daily.skip", "true");
        System.setProperty("LLM_API_KEY", "sk-test");

        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        com.jujin.freeway.boot.AppRuntime app = null;
        try {
            Path cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
            Files.createDirectories(cacheDir);
            Files.writeString(cacheDir.resolve("stocks.jsonl"),
                "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                    + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");

            app = com.jujin.freeway.boot.FreewayApp.create(
                    new com.jujin.harness.app.AppModule(),
                    new ChatModule(),
                    new com.jujin.harness.app.profile.ProfileModule(),
                    new com.jujin.harness.app.web.EventStreamModule(),
                    new DbModule(), new com.jujin.harness.market.DataModule(),
                    new com.jujin.harness.infra.InfraModule(),
                    new com.jujin.harness.app.diagnosis.DiagnosisModule(),
                    new com.jujin.harness.app.backtest.BacktestModule(),
                    new com.jujin.harness.app.portfolio.PortfolioModule(),
                    new com.jujin.harness.app.ops.OpsModule(),
                    new com.jujin.harness.app.scheduler.SchedulerModule(),
                    new FlowModule(), new HttpModule())
                .config(com.jujin.harness.app.AppConfigLoader.load(
                    com.jujin.harness.app.AgentApp.class.getClassLoader()))
                .autoDiscovery(false)
                .start();

            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            var chat = app.get(ChatAgent.class);
            String s1 = chat.createSession("local", "default");
            String s2 = chat.createSession("local", "default");

            assertEquals(ApprovalMode.ASK, chat.approvalMode(s1));
            chat.setApprovalMode(s1, ApprovalMode.AUTO);
            assertEquals(ApprovalMode.AUTO, chat.approvalMode(s1));
            assertEquals(ApprovalMode.ASK, chat.approvalMode(s2), "模式按会话隔离");
            assertSame(chat.approvalScope(s1), chat.approvalScope(s1), "同一会话同一 scope");
            assertTrue(chat.pendingApprovals(s1).isEmpty());
            assertEquals(0, chat.status(s1).pendingHitl());

            chat.setApprovalMode(null, ApprovalMode.READONLY);
            assertEquals(ApprovalMode.READONLY, chat.approvalMode(""));
            assertEquals(ApprovalMode.AUTO, chat.approvalMode(s1), "默认 scope 不影响真实会话");

            var status = chat.status(s1);
            assertFalse(status.busy());
            assertFalse(status.occupied());
            assertTrue(status.removable());
            assertEquals(0, status.queuedSteers());
            assertNull(status.activeRunId());
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            for (var entry : previous.entrySet()) {
                if (entry.getValue() == null) System.clearProperty(entry.getKey());
                else System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }

    private int decisionCount() throws Exception {
        return (int) auditEvents().stream().filter(e -> "decision".equals(e.get("event"))).count();
    }

    private int completeCount() throws Exception {
        return (int) auditEvents().stream()
            .filter(e -> "batch_complete".equals(e.get("event"))).count();
    }
}
