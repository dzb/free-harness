package com.jujin.agent.app;

import com.jujin.agent.data.MetricEvent;
import com.jujin.freeway.ioc.EventBus;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.Test;

import java.util.Map;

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
        bus.publish(new MetricEvent.CacheHit("search", "key1"));
        bus.publish(new MetricEvent.CacheHit("search", "key2"));
        bus.publish(new MetricEvent.CacheMiss("search", "key3"));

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
        bus.publish(new MetricEvent.DiagnosisStarted("600519", "CN", "full"));
        bus.publish(new MetricEvent.DiagnosisSuccess("600519", "CN", 5000L));
        bus.publish(new MetricEvent.DiagnosisStarted("AAPL", "US", "light"));
        bus.publish(new MetricEvent.DiagnosisFailure("AAPL", "US", "timeout"));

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
        bus.publish(new MetricEvent.AdapterLatency("tencent-quote", 100L));
        bus.publish(new MetricEvent.AdapterLatency("tencent-quote", 200L));
        bus.publish(new MetricEvent.AdapterLatency("tencent-quote", 150L));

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

        bus.publish(new MetricEvent.DataCollectionComplete(50, 12000L));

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
    }
}
