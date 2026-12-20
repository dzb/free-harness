package com.jujin.harness.app;

import com.jujin.harness.market.MetricEvent;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.ConcurrentHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Centralized metrics collector — subscribes to MetricEvent via EventBus
 * and aggregates statistics for the {@code /api/metrics} endpoint.
 *
 * <p>Thread-safe: all counters use atomic operations or concurrent data structures.
 *
 * <p>Lifecycle: initialized at startup via RuntimeHook, subscribes to EventBus.
 */
public final class MetricsCollector {

    private static final Logger LOG = LoggerFactory.getLogger(MetricsCollector.class);

    // ── Cache metrics ──────────────────────────────────────────
    private final Map<String, LongAdder> cacheHits = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> cacheMisses = new ConcurrentHashMap<>();

    // ── Adapter metrics ────────────────────────────────────────
    private final Map<String, LatencyStats> adapterLatency = new ConcurrentHashMap<>();

    // ── Diagnosis metrics ──────────────────────────────────────
    private final LongAdder diagnosisTotal = new LongAdder();
    private final LongAdder diagnosisSuccess = new LongAdder();
    private final LongAdder diagnosisFailure = new LongAdder();
    private final AtomicLong lastDiagnosisDurationMs = new AtomicLong();

    // ── LLM metrics ────────────────────────────────────────────
    private final LongAdder llmTokensUsed = new LongAdder();
    private volatile double llmEstimatedCost = 0.0;

    // ── Data collection ────────────────────────────────────────
    private final AtomicLong lastCollectionStockCount = new AtomicLong();
    private final AtomicLong lastCollectionDurationMs = new AtomicLong();
    private volatile Instant lastCollectionTime = null;

    // ── Startup time ───────────────────────────────────────────
    private final Instant startTime = Instant.now();

    private final com.jujin.harness.agent.tool.ToolRuntime toolRuntime;
    private final com.jujin.harness.app.audit.ToolAudit toolAudit;

    /** 兼容旧测试/嵌入（无 ToolRuntime/ToolAudit）。 */
    public MetricsCollector(EventBus bus) {
        this(bus, null, null);
    }

    /** 兼容旧测试/嵌入（无 ToolAudit）。 */
    public MetricsCollector(EventBus bus,
                            com.jujin.harness.agent.tool.ToolRuntime toolRuntime) {
        this(bus, toolRuntime, null);
    }

    @Inject
    public MetricsCollector(EventBus bus,
                            com.jujin.harness.agent.tool.ToolRuntime toolRuntime,
                            com.jujin.harness.app.audit.ToolAudit toolAudit) {
        this.toolRuntime = toolRuntime;
        this.toolAudit = toolAudit;
        LOG.info("MetricsCollector initializing, subscribing to MetricEvent");

        // Subscribe to all metric events
        bus.subscribeEvent(MetricEvent.CacheHit.class, this::onCacheHit);
        bus.subscribeEvent(MetricEvent.CacheMiss.class, this::onCacheMiss);
        bus.subscribeEvent(MetricEvent.AdapterLatency.class, this::onAdapterLatency);
        bus.subscribeEvent(MetricEvent.DiagnosisStarted.class, this::onDiagnosisStarted);
        bus.subscribeEvent(MetricEvent.DiagnosisSuccess.class, this::onDiagnosisSuccess);
        bus.subscribeEvent(MetricEvent.DiagnosisFailure.class, this::onDiagnosisFailure);
        bus.subscribeEvent(MetricEvent.LlmTokenUsage.class, this::onLlmTokenUsage);
        bus.subscribeEvent(MetricEvent.DataCollectionComplete.class, this::onDataCollection);

        LOG.info("MetricsCollector ready");
    }

    // ── Event handlers ─────────────────────────────────────────

    private void onCacheHit(MetricEvent.CacheHit event) {
        cacheHits.computeIfAbsent(event.cacheType(), k -> new LongAdder()).increment();
    }

    private void onCacheMiss(MetricEvent.CacheMiss event) {
        cacheMisses.computeIfAbsent(event.cacheType(), k -> new LongAdder()).increment();
    }

    private void onAdapterLatency(MetricEvent.AdapterLatency event) {
        adapterLatency.computeIfAbsent(event.adapterName(), k -> new LatencyStats())
            .record(event.milliseconds());
    }

    private void onDiagnosisStarted(MetricEvent.DiagnosisStarted event) {
        diagnosisTotal.increment();
    }

    private void onDiagnosisSuccess(MetricEvent.DiagnosisSuccess event) {
        diagnosisSuccess.increment();
        lastDiagnosisDurationMs.set(event.durationMs());
    }

    private void onDiagnosisFailure(MetricEvent.DiagnosisFailure event) {
        diagnosisFailure.increment();
        LOG.warn("Diagnosis failed for {}: {}", event.code(), event.error());
    }

    private void onLlmTokenUsage(MetricEvent.LlmTokenUsage event) {
        llmTokensUsed.add(event.tokensUsed());
        synchronized (this) {
            llmEstimatedCost += event.estimatedCost();
        }
    }

    private void onDataCollection(MetricEvent.DataCollectionComplete event) {
        lastCollectionStockCount.set(event.stockCount());
        lastCollectionDurationMs.set(event.durationMs());
        lastCollectionTime = Instant.now();
    }

    // ── Public API ─────────────────────────────────────────────

    /**
     * Generate metrics report as a Map for JSON serialization.
     */
    public Map<String, Object> report() {
        var m = new LinkedHashMap<String, Object>();

        // System
        m.put("uptime", formatDuration(Duration.between(startTime, Instant.now())));
        m.put("startTime", startTime.toString());

        // Cache
        var cache = new LinkedHashMap<String, Object>();
        long totalHits = cacheHits.values().stream().mapToLong(LongAdder::sum).sum();
        long totalMisses = cacheMisses.values().stream().mapToLong(LongAdder::sum).sum();
        long total = totalHits + totalMisses;
        cache.put("hitRate", total > 0 ? (double) totalHits / total : 0.0);
        cache.put("totalHits", totalHits);
        cache.put("totalMisses", totalMisses);
        cache.put("byType", cacheStatsByType());
        m.put("cache", cache);

        // Adapters
        var adapters = new LinkedHashMap<String, Object>();
        for (var entry : adapterLatency.entrySet()) {
            adapters.put(entry.getKey(), entry.getValue().toMap());
        }
        m.put("adapters", adapters);

        // Diagnosis
        var diag = new LinkedHashMap<String, Object>();
        long diagTotal = diagnosisTotal.sum();
        long diagSuccess = diagnosisSuccess.sum();
        long diagFail = diagnosisFailure.sum();
        diag.put("total", diagTotal);
        diag.put("success", diagSuccess);
        diag.put("failed", diagFail);
        diag.put("successRate", diagTotal > 0 ? (double) diagSuccess / diagTotal : 0.0);
        diag.put("lastDurationMs", lastDiagnosisDurationMs.get());
        m.put("diagnosis", diag);

        // LLM
        var llm = new LinkedHashMap<String, Object>();
        llm.put("tokensUsed", llmTokensUsed.sum());
        llm.put("estimatedCost", String.format("$%.2f", llmEstimatedCost));
        // prompt-cache 命中率（前缀稳定性纪律的度量；AGENTS.md 缓存禁令清单——
        // 基准直连官方 ≥0.8，显著回落即前缀被改动破坏）
        int hitPct = com.jujin.harness.diagnosis.HttpLlmClient.cacheHitPercent();
        llm.put("cacheHitPercent", hitPct);
        llm.put("cacheHitTokens", com.jujin.harness.diagnosis.HttpLlmClient.totalCacheHitTokens());
        llm.put("promptTokens", com.jujin.harness.diagnosis.HttpLlmClient.totalPromptTokens());
        m.put("llm", llm);
        m.put("llmCacheHitRate", hitPct < 0 ? null : hitPct / 100.0);

        // Agent 循环预算（进程内累计、重启清零）：source → runs / budgetExhausted
        m.put("agentBudget", com.jujin.harness.agent.runner.AgentRunner.stats());

        // 因子面板命中/构建（进程内累计、重启清零）
        m.put("factorPanel", com.jujin.harness.strategy.FactorPanelMetrics.snapshot());
        // DuckDB 分析层读取/回退/连接池/manifest 观测（进程内累计、重启清零）
        m.put("analytics", com.jujin.harness.market.analytics.DuckDbAnalyticsReader.statusSnapshot());

        // Data collection
        if (lastCollectionTime != null) {
            var coll = new LinkedHashMap<String, Object>();
            coll.put("lastTime", lastCollectionTime.toString());
            coll.put("stockCount", lastCollectionStockCount.get());
            coll.put("durationMs", lastCollectionDurationMs.get());
            m.put("dataCollection", coll);
        }

        m.put("backgroundTasks", com.jujin.harness.kernel.BackgroundTaskMetrics.snapshot());
        m.put("toolResource", toolRuntime == null ? Map.of() : toolRuntime.snapshot());
        m.put("toolAudit", toolAudit == null ? Map.of(
            "recorded", 0L, "writeFailures", 0L, "lastTimestamp", 0L,
            "byStatus", Map.of(), "byTool", Map.of(), "fileBytes", 0L,
            "rotatedFiles", 0) : toolAudit.snapshot());

        return m;
    }

    private Map<String, Object> cacheStatsByType() {
        var result = new LinkedHashMap<String, Object>();
        var allTypes = new TreeSet<String>();
        allTypes.addAll(cacheHits.keySet());
        allTypes.addAll(cacheMisses.keySet());

        for (String type : allTypes) {
            long hits = cacheHits.getOrDefault(type, new LongAdder()).sum();
            long misses = cacheMisses.getOrDefault(type, new LongAdder()).sum();
            long total = hits + misses;
            var stats = new LinkedHashMap<String, Object>();
            stats.put("hits", hits);
            stats.put("misses", misses);
            stats.put("hitRate", total > 0 ? (double) hits / total : 0.0);
            result.put(type, stats);
        }
        return result;
    }

    private static String formatDuration(Duration d) {
        long hours = d.toHours();
        long mins = d.toMinutesPart();
        long secs = d.toSecondsPart();
        return String.format("%dh %dm %ds", hours, mins, secs);
    }

    // ── Latency statistics helper ──────────────────────────────

    private static class LatencyStats {
        private final LongAdder count = new LongAdder();
        private final LongAdder sum = new LongAdder();
        private volatile long min = Long.MAX_VALUE;
        private volatile long max = Long.MIN_VALUE;

        synchronized void record(long ms) {
            count.increment();
            sum.add(ms);
            if (ms < min) min = ms;
            if (ms > max) max = ms;
        }

        Map<String, Object> toMap() {
            long cnt = count.sum();
            var m = new LinkedHashMap<String, Object>();
            m.put("count", cnt);
            m.put("avgMs", cnt > 0 ? sum.sum() / cnt : 0);
            m.put("minMs", min == Long.MAX_VALUE ? 0 : min);
            m.put("maxMs", max == Long.MIN_VALUE ? 0 : max);
            return m;
        }
    }
}
