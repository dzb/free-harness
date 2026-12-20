package com.jujin.harness.app;

import com.jujin.harness.market.MetricEvent;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.Freeway;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Test MetricsCollector event handling and report generation.
 */
class MetricsCollectorTest {

    private EventBus createEventBus() {
        // Create minimal container with EventBus
        var container = Freeway.create(binder -> {
            // Empty module - EventBus is automatically provided
        });
        return container.get(EventBus.class);
    }

    @Test
    void testCacheMetrics() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        // Publish cache events
        bus.publishEvent(new MetricEvent.CacheHit("search", "key1"));
        bus.publishEvent(new MetricEvent.CacheHit("search", "key2"));
        bus.publishEvent(new MetricEvent.CacheMiss("search", "key3"));

        var report = collector.report();
        assertNotNull(report);
        assertTrue(report.containsKey("cache"));

        @SuppressWarnings("unchecked")
        var cache = (Map<String, Object>) report.get("cache");
        assertEquals(2L, cache.get("totalHits"));
        assertEquals(1L, cache.get("totalMisses"));
        assertEquals(2.0 / 3.0, (Double) cache.get("hitRate"), 0.01);
    }

    @Test
    void testDiagnosisMetrics() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        // Publish diagnosis events
        bus.publishEvent(new MetricEvent.DiagnosisStarted("600519", "CN", "full"));
        bus.publishEvent(new MetricEvent.DiagnosisSuccess("600519", "CN", 5000L));
        bus.publishEvent(new MetricEvent.DiagnosisStarted("AAPL", "US", "light"));
        bus.publishEvent(new MetricEvent.DiagnosisFailure("AAPL", "US", "timeout"));

        var report = collector.report();
        @SuppressWarnings("unchecked")
        var diag = (Map<String, Object>) report.get("diagnosis");
        assertEquals(2L, diag.get("total"));
        assertEquals(1L, diag.get("success"));
        assertEquals(1L, diag.get("failed"));
        assertEquals(0.5, (Double) diag.get("successRate"), 0.01);
        assertEquals(5000L, diag.get("lastDurationMs"));
    }

    @Test
    void testAdapterLatency() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        // Publish adapter latency events
        bus.publishEvent(new MetricEvent.AdapterLatency("tencent-quote", 100L));
        bus.publishEvent(new MetricEvent.AdapterLatency("tencent-quote", 200L));
        bus.publishEvent(new MetricEvent.AdapterLatency("tencent-quote", 150L));

        var report = collector.report();
        @SuppressWarnings("unchecked")
        var adapters = (Map<String, Object>) report.get("adapters");
        assertTrue(adapters.containsKey("tencent-quote"));

        @SuppressWarnings("unchecked")
        var stats = (Map<String, Object>) adapters.get("tencent-quote");
        assertEquals(3L, stats.get("count"));
        assertEquals(150L, stats.get("avgMs"));
        assertEquals(100L, stats.get("minMs"));
        assertEquals(200L, stats.get("maxMs"));
    }

    @Test
    void testDataCollectionMetrics() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        bus.publishEvent(new MetricEvent.DataCollectionComplete(50, 12000L));

        var report = collector.report();
        assertTrue(report.containsKey("dataCollection"));

        @SuppressWarnings("unchecked")
        var coll = (Map<String, Object>) report.get("dataCollection");
        assertEquals(50L, coll.get("stockCount"));
        assertEquals(12000L, coll.get("durationMs"));
    }

    @Test
    void testReportStructure() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        var report = collector.report();
        assertNotNull(report);
        assertTrue(report.containsKey("uptime"));
        assertTrue(report.containsKey("startTime"));
        assertTrue(report.containsKey("cache"));
        assertTrue(report.containsKey("adapters"));
        assertTrue(report.containsKey("diagnosis"));
        assertTrue(report.containsKey("llm"));
        assertTrue(report.containsKey("analytics"), "分析层观测段应进 /api/metrics");
        @SuppressWarnings("unchecked")
        var analytics = (Map<String, Object>) report.get("analytics");
        assertTrue(analytics.containsKey("reads"));
        assertTrue(analytics.containsKey("fallbacks"));
        assertTrue(analytics.containsKey("pool"));
        assertTrue(analytics.containsKey("manifest"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportIncludesAgentBudgetSection() {
        var collector = new MetricsCollector(createEventBus());

        var report = collector.report();
        assertTrue(report.containsKey("agentBudget"), "预算截断率要从 /api/metrics 能读到");

        var budget = (Map<String, Object>) report.get("agentBudget");
        assertNotNull(budget.get("bySource"), "按 source 分桶");
        assertNotNull(budget.get("totals"), "总计");
        var totals = (Map<String, Object>) budget.get("totals");
        assertTrue(totals.containsKey("runs"));
        assertTrue(totals.containsKey("budgetExhausted"));
        assertTrue(totals.containsKey("budgetExhaustedRate"));
    }

    @Test
    void reportIncludesBackgroundTasksAndToolResourceWithoutBreakingOldKeys() {
        var bus = createEventBus();
        var collector = new MetricsCollector(bus);

        var report = collector.report();

        assertTrue(report.containsKey("backgroundTasks"), report.keySet().toString());
        assertTrue(report.containsKey("toolResource"), report.keySet().toString());
        assertTrue(report.get("toolResource") instanceof Map<?, ?>);
        // 旧字段仍在
        assertTrue(report.containsKey("llmCacheHitRate"), report.keySet().toString());
        assertTrue(report.containsKey("diagnosis"), report.keySet().toString());
    }

    @Test
    void reportUsesToolRuntimeSnapshotWhenPresent() {
        var bus = createEventBus();
        var runtime = new com.jujin.harness.agent.tool.ToolRuntime(
            new com.jujin.harness.agent.tool.PermissionEngine(
                java.util.List.of(), com.jujin.harness.agent.tool.PermissionEngine.Decision.ALLOW));
        var collector = new MetricsCollector(bus, runtime);

        var resource = (Map<?, ?>) collector.report().get("toolResource");

        assertTrue(resource.containsKey("acquired"), resource.toString());
        assertTrue(resource.containsKey("busy"), resource.toString());
        assertTrue(resource.containsKey("active"), resource.toString());
        assertTrue(resource.containsKey("abandoned"), resource.toString());
    }

    @Test
    void reportIncludesToolAuditNodeWithThreeArgConstructor() {
        var bus = createEventBus();
        // ToolAudit 指定临时文件，避免写用户目录
        java.nio.file.Path file;
        try {
            file = java.nio.file.Files.createTempDirectory("audit-metrics").resolve("tools.jsonl");
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
        var audit = new com.jujin.harness.app.audit.ToolAudit(file, 1_000_000, 2);
        audit.emit(new com.jujin.harness.agent.tool.ToolAuditEvent("ta-1", 1L, "s", "t", "fp",
            com.jujin.harness.agent.tool.ToolDef.ResourceClass.LIGHT,
            com.jujin.harness.agent.tool.ToolDef.SideEffect.READ,
            com.jujin.harness.agent.tool.ToolAuditEvent.Status.OK, null, 1L, 2,
            false, false, ""));
        var collector = new MetricsCollector(bus, null, audit);

        var node = (Map<?, ?>) collector.report().get("toolAudit");

        assertEquals(1L, node.get("recorded"));
        assertEquals(0L, node.get("writeFailures"));
        assertTrue(node.containsKey("byStatus"));
        assertTrue(node.containsKey("fileBytes"));
    }

    @Test
    void reportToolAuditIsZeroedWhenNotWired() {
        var collector = new MetricsCollector(createEventBus());

        var node = (Map<?, ?>) collector.report().get("toolAudit");

        assertEquals(0L, node.get("recorded"));
        assertEquals(0L, node.get("writeFailures"));
        assertEquals(0L, node.get("lastTimestamp"));
    }
}
