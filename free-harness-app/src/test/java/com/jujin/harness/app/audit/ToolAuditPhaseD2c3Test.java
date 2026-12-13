package com.jujin.harness.app.audit;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.harness.agent.tool.ToolAuditEvent;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.MetricsCollector;
import com.jujin.harness.app.MetricsHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D2c-3 补充契约（ToolAuditTest/MetricsCollectorTest 之外）：
 * snapshot 计数/写失败/轮转/并发、MetricsCollector 单/双/三参降级、/api/metrics 旧键 + toolAudit。
 */
class ToolAuditPhaseD2c3Test {

    @TempDir
    Path dir;

    private static ToolAuditEvent event(long ts, String tool, ToolAuditEvent.Status status) {
        return new ToolAuditEvent("ta-" + ts + "-" + tool, ts, "s1", tool, "fp-" + tool,
            ToolDef.ResourceClass.HEAVY, ToolDef.SideEffect.READ, status,
            "ok", 1L, 10, false, false, "r");
    }

    private ToolAudit audit(long maxBytes, int keep) {
        return new ToolAudit(dir.resolve("tools.jsonl"), maxBytes, keep);
    }

    private static long num(Map<String, Object> m, String key) {
        return ((Number) m.get(key)).longValue();
    }

    @Test
    void emptySnapshotAndNullEventIgnored() {
        var a = audit(1_000_000, 2);
        var s = a.snapshot();
        assertEquals(0, num(s, "recorded"));
        assertEquals(0, num(s, "writeFailures"));
        assertEquals(0, num(s, "lastTimestamp"));
        assertEquals(Map.of(), s.get("byStatus"));
        assertEquals(Map.of(), s.get("byTool"));
        assertEquals(0, num(s, "fileBytes"));
        assertEquals(0, ((Number) s.get("rotatedFiles")).intValue());

        a.emit(null);
        assertEquals(0, num(a.snapshot(), "recorded"), "null 事件不得计数");
    }

    @SuppressWarnings("unchecked")
    @Test
    void successCountersStatusToolTimestampAndDefensiveCopy() {
        var a = audit(1_000_000, 2);
        a.emit(event(100, "get_quote", ToolAuditEvent.Status.OK));
        a.emit(event(200, "get_quote", ToolAuditEvent.Status.OK));
        a.emit(event(300, "backfill_data", ToolAuditEvent.Status.FAILED));

        var s = a.snapshot();
        assertEquals(3, num(s, "recorded"));
        assertEquals(0, num(s, "writeFailures"));
        assertEquals(300, num(s, "lastTimestamp"));
        var byStatus = (Map<String, Object>) s.get("byStatus");
        assertEquals(2, ((Number) byStatus.get("OK")).longValue());
        assertEquals(1, ((Number) byStatus.get("FAILED")).longValue());
        var byTool = (Map<String, Object>) s.get("byTool");
        assertEquals(2, ((Number) byTool.get("get_quote")).longValue());
        assertEquals(1, ((Number) byTool.get("backfill_data")).longValue());
        assertTrue(num(s, "fileBytes") > 0);

        byStatus.put("HACK", 999);
        assertEquals(2, ((Map<?, ?>) a.snapshot().get("byStatus")).size(),
            "snapshot 必须是防御性拷贝");
    }

    @Test
    void writeFailuresAreCountedAndFailOpen() throws Exception {
        Path parentFile = dir.resolve("blocked-parent");
        Files.writeString(parentFile, "x", StandardCharsets.UTF_8);
        var a = new ToolAudit(parentFile.resolve("tools.jsonl"), 1024, 2);

        assertDoesNotThrow(() -> {
            a.emit(event(1, "t", ToolAuditEvent.Status.OK));
            a.emit(event(2, "t", ToolAuditEvent.Status.OK));
        });
        var s = a.snapshot();
        assertEquals(0, num(s, "recorded"), "写失败不得计入 recorded");
        assertEquals(2, num(s, "writeFailures"));
        assertEquals(0, num(s, "lastTimestamp"), "失败事件不更新 lastTimestamp");
    }

    @SuppressWarnings("unchecked")
    @Test
    void rotationKeepsCountersAndSnapshotFiles() throws Exception {
        var a = audit(2048, 2);
        for (int i = 0; i < 50; i++) {
            a.emit(event(1_000 + i, i % 2 == 0 ? "a" : "b", ToolAuditEvent.Status.OK));
        }
        var s = a.snapshot();
        assertEquals(50, num(s, "recorded"), "轮转不得清零进程计数");
        var byTool = (Map<String, Object>) s.get("byTool");
        assertEquals(25, ((Number) byTool.get("a")).longValue());
        assertEquals(25, ((Number) byTool.get("b")).longValue());
        assertEquals(1_049, num(s, "lastTimestamp"));
        assertTrue(((Number) s.get("rotatedFiles")).intValue() >= 1, s.toString());
        assertTrue(num(s, "fileBytes") <= 2048, s.toString());
    }

    @Test
    void concurrentEmitsDoNotLoseCounters() throws Exception {
        var a = audit(50_000_000, 2);
        var threads = new ArrayList<Thread>();
        int per = 30;
        for (int t = 0; t < 8; t++) {
            int tt = t;
            threads.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < per; i++) {
                    a.emit(event(10_000 + tt * 100 + i, "tool_" + (i % 3),
                        ToolAuditEvent.Status.OK));
                }
            }));
        }
        for (var th : threads) th.join(10_000);

        var s = a.snapshot();
        assertEquals(8 * per, num(s, "recorded"));
        assertEquals(0, num(s, "writeFailures"));
        @SuppressWarnings("unchecked")
        var byTool = (Map<String, Object>) s.get("byTool");
        long sum = byTool.values().stream().mapToLong(v -> ((Number) v).longValue()).sum();
        assertEquals(8 * per, sum, "byTool 汇总必须等于总计数");
    }

    // ── MetricsCollector 构造 / report ─────────────────────────

    private static EventBus bus() {
        var c = Freeway.create(binder -> { });
        return c.get(EventBus.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toolAuditNode(MetricsCollector c) {
        return (Map<String, Object>) c.report().get("toolAudit");
    }

    @Test
    void metricsCollectorOneTwoThreeArgsDegradeGracefully() {
        var one = new MetricsCollector(bus());
        var node1 = toolAuditNode(one);
        assertEquals(0, ((Number) node1.get("recorded")).longValue());
        assertEquals(Map.of(), node1.get("byStatus"));
        assertEquals(Map.of(), one.report().get("toolResource"), "无 runtime 时降级为空");

        var runtime = new com.jujin.harness.agent.tool.ToolRuntime(
            new com.jujin.harness.agent.tool.PermissionEngine(List.of(),
                com.jujin.harness.agent.tool.PermissionEngine.Decision.ALLOW));
        var two = new MetricsCollector(bus(), runtime);
        assertTrue(two.report().get("toolResource") instanceof Map);
        assertEquals(0, ((Number) toolAuditNode(two).get("recorded")).longValue(),
            "双参仍无 ToolAudit");

        var audit = audit(1_000_000, 2);
        audit.emit(event(500, "x", ToolAuditEvent.Status.OK));
        var three = new MetricsCollector(bus(), runtime, audit);
        var node3 = toolAuditNode(three);
        assertEquals(1, ((Number) node3.get("recorded")).longValue());
        assertEquals(500, ((Number) node3.get("lastTimestamp")).longValue());
        assertTrue(((Number) node3.get("fileBytes")).longValue() > 0);
        assertTrue(((Number) node3.get("rotatedFiles")) != null);
    }

    @SuppressWarnings("unchecked")
    @Test
    void apiMetricsKeepsOldKeysAndExposesToolAudit() throws Exception {
        var audit = audit(1_000_000, 2);
        audit.emit(event(700, "get_quote", ToolAuditEvent.Status.OK));

        var collector = new MetricsCollector(bus(), null, audit);
        var report = collector.report();
        for (String key : List.of("cache", "adapters", "diagnosis", "llm",
            "llmCacheHitRate", "agentBudget", "factorPanel", "backgroundTasks",
            "toolResource", "toolAudit")) {
            assertTrue(report.containsKey(key), "旧/新 metrics 键缺失: " + key);
        }
        var auditNode = (Map<String, Object>) report.get("toolAudit");
        assertEquals(1, ((Number) auditNode.get("recorded")).longValue());
        assertEquals(1, ((Map<?, ?>) auditNode.get("byStatus")).size());
        assertEquals(1, ((Map<?, ?>) auditNode.get("byTool")).size());

        // Handler 直接返回 report
        var captured = new Object[2];
        HttpExchange ex = (HttpExchange) Proxy.newProxyInstance(
            HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
            (proxy, method, args) -> {
                if (method.getName().equals("sendJson")) {
                    captured[0] = args[0];
                    captured[1] = args[1];
                    return null;
                }
                Class<?> rt = method.getReturnType();
                if (!rt.isPrimitive()) return null;
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                return null;
            });
        new MetricsHandler(collector).handle(ex);
        assertEquals(200, captured[0]);
        var body = (Map<String, Object>) captured[1];
        assertEquals(report.size(), body.size(), "handler 必须原样返回 report");
        assertTrue(body.containsKey("toolAudit"));
    }
}
