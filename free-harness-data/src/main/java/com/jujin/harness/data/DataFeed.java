package com.jujin.harness.data;

import com.jujin.harness.data.model.DataCategory;
import com.jujin.harness.data.model.DataItem;
import com.jujin.harness.data.model.DataTopic;
import com.jujin.harness.data.spi.SourceAdapter;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Multi-source data feed backed by contributed {@link SourceAdapter}s.
 *
 * <p>Features:
 * <ul>
 *   <li><b>Parallel collect</b> — runs ALL matching adapters concurrently, merges by credibility</li>
 *   <li><b>Failover chain</b> — {@link #fetch} tries adapters in priority order, returns first hit</li>
 *   <li><b>Health-aware routing</b> — adapters with consecutive failures are auto-disabled;
 *       periodically re-enabled for recovery checks</li>
 * </ul>
 */
public final class DataFeed {

    private static final Logger LOG = LoggerFactory.getLogger(DataFeed.class);

    /** Consecutive failures before an adapter is auto-disabled. */
    private static final int FAILURE_THRESHOLD = 3;

    /** How often to re-enable disabled adapters for a recovery probe. */
    private static final Duration RECOVERY_INTERVAL = Duration.ofMinutes(5);

    /**
     * Health probe stock code — 全市场流动性最好的标的之一。
     * 仅用于验证「至少一个适配器活着」，不依赖其价格数据正确性。
     */
    private static final String HEALTH_PROBE_CODE = "600519";

    private final List<SourceAdapter> adapters;
    /** Adapter names disabled by health tracker. */
    private final Set<String> disabled = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, FailureRecord> failures = new ConcurrentHashMap<>();
    private final ScheduledExecutorService recoveryScheduler;

    @com.jujin.freeway.ioc.annotation.Inject
    public DataFeed(List<SourceAdapter> adapters) {
        this.adapters = List.copyOf(adapters);
        this.recoveryScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "datafeed-recovery");
            t.setDaemon(true);
            return t;
        });
        this.recoveryScheduler.scheduleAtFixedRate(
            this::recoverAdapters, 1, RECOVERY_INTERVAL.toMinutes(), TimeUnit.MINUTES);
    }

    // ═══════════════════════════════════════════════════════════════
    // Health-aware adapter routing
    // ═══════════════════════════════════════════════════════════════

    private record FailureRecord(int count, Instant lastFailure) {}

    /** Called after each adapter failure. Disables adapter if threshold exceeded. */
    void recordFailure(SourceAdapter adapter) {
        String name = adapter.name();
        FailureRecord rec = failures.merge(name,
            new FailureRecord(1, Instant.now()),
            (old, __) -> new FailureRecord(old.count() + 1, Instant.now()));
        if (rec.count() >= FAILURE_THRESHOLD && !disabled.contains(name)) {
            disabled.add(name);
            LOG.warn("Adapter [{}] disabled after {} consecutive failures (last: {})",
                name, rec.count(), rec.lastFailure());
        }
    }

    /** Called after each successful adapter fetch. Resets failure count. */
    void recordSuccess(SourceAdapter adapter) {
        String name = adapter.name();
        FailureRecord prev = failures.remove(name);
        if (prev != null) {
            LOG.info("Adapter [{}] recovered after {} failures", name, prev.count());
        }
    }

    /** Periodically re-enable disabled adapters to probe recovery. */
    void recoverAdapters() {
        for (var a : adapters) {
            if (disabled.contains(a.name())) {
                disabled.remove(a.name());
                LOG.info("Adapter [{}] re-enabled for recovery probe", a.name());
            }
        }
    }

    /** Get a snapshot of adapter health for diagnostics. */
    public Map<String, Object> adapterHealth() {
        var result = new LinkedHashMap<String, Object>();
        for (var a : adapters) {
            var m = new LinkedHashMap<String, Object>();
            m.put("enabled", !disabled.contains(a.name()));
            m.put("topics", a.topics().stream().map(Enum::name).toList());
            m.put("markets", a.markets().stream().map(Enum::name).toList());
            FailureRecord rec = failures.get(a.name());
            if (rec != null) {
                m.put("failures", rec.count());
                m.put("lastFailure", rec.lastFailure().toString());
            } else {
                m.put("failures", 0);
            }
            result.put(a.name(), m);
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════════
    // Data collection
    // ═══════════════════════════════════════════════════════════════

    /** Collect live data — same as collect(topic, code, market, null). */
    public DataItem collect(DataTopic topic, String code, Market market) {
        return collect(topic, code, market, null);
    }

    /**
     * Collect from ALL matching (enabled) adapters in parallel, merging by credibility.
     * If an adapter fails, it is recorded and skipped — other adapters still contribute.
     */
    public DataItem collect(DataTopic topic, String code, Market market, LocalDate asOfDate) {
        var candidates = adapters.stream()
            .filter(a -> !disabled.contains(a.name()) && a.topics().contains(topic) && a.markets().contains(market))
            .toList();
        if (candidates.isEmpty()) return TopicNormalizer.normalize(topic, List.of());

        var allItems = new ArrayList<DataItem>();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<List<DataItem>>>();
            for (var a : candidates) {
                futures.add(exec.submit(() -> {
                    try {
                        var items = a.fetch(topic, code, market, asOfDate);
                        recordSuccess(a);
                        return items;
                    } catch (Exception e) {
                        // 限流（429 等）是暂时信号，不计入熔断计数 — 退避后通常可恢复
                        if (e instanceof com.jujin.harness.data.spi.RateLimitedException) {
                            LOG.debug("{} rate-limited for {}@{}: {}", a.name(), code, market, e.getMessage());
                        } else {
                            recordFailure(a);
                            LOG.warn("{} failed for {}@{}: {}", a.name(), code, market, e.getMessage());
                        }
                        return List.<DataItem>of();
                    }
                }));
            }
            for (var f : futures) {
                try { allItems.addAll(f.get(5, TimeUnit.SECONDS)); }
                catch (Exception e) { /* handled per-adapter above */ }
            }
        }
        return TopicNormalizer.normalize(topic, allItems);
    }

    /**
     * Fetch from adapters — returns first non-empty result (failover chain).
     * Skips disabled adapters automatically.
     */
    public List<DataItem> fetch(DataTopic topic, String code, Market market) {
        List<String> errors = new ArrayList<>();
        for (var a : adapters) {
            if (disabled.contains(a.name()) || !a.topics().contains(topic) || !a.markets().contains(market))
                continue;
            try {
                var items = a.fetch(topic, code, market);
                if (!items.isEmpty()) {
                    recordSuccess(a);
                    LOG.debug("{} → {} items for {}@{}", a.name(), items.size(), code, market);
                    return items;
                }
            } catch (Exception e) {
                // 限流是暂时信号，不计入熔断计数（退避重试后仍限流才算"本趟失败"）
                if (e instanceof com.jujin.harness.data.spi.RateLimitedException) {
                    LOG.debug("{} rate-limited for {}@{}: {}", a.name(), code, market, e.getMessage());
                } else {
                    recordFailure(a);
                }
                errors.add(a.name() + ": " + e.getMessage());
                LOG.warn("{} failed for {}@{}: {}", a.name(), code, market, e.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            LOG.warn("All adapters failed for {}@{}: {}", code, market, errors);
        }
        return List.of();
    }

    public Map<DataTopic, List<DataItem>> fetchBatch(Set<DataTopic> topics, String code, Market market) {
        var results = new LinkedHashMap<DataTopic, List<DataItem>>();
        for (var topic : topics) results.put(topic, fetch(topic, code, market));
        return results;
    }

    public Map<DataCategory, List<DataItem>> groupByCategory(List<DataItem> items) {
        var result = new LinkedHashMap<DataCategory, List<DataItem>>();
        for (var item : items)
            result.computeIfAbsent(item.category(), k -> new ArrayList<>()).add(item);
        return result;
    }

    // ═══════════════════════════════════════════════════════════════
    // Health check
    // ═══════════════════════════════════════════════════════════════

    /**
     * Health check — two-tier:
     * <ol>
     *   <li>Is at least one (enabled) adapter registered for this topic?</li>
     *   <li>Did the probe fetch return data?</li>
     * </ol>
     */
    public Map<String, Object> healthCheck() {
        var result = new LinkedHashMap<String, Object>();
        for (var topic : DataTopic.values()) {
            String t = topic.name();
            var enabled = adapters.stream()
                .anyMatch(a -> !disabled.contains(a.name()) && a.topics().contains(topic));
            var registered = adapters.stream()
                .anyMatch(a -> a.topics().contains(topic));

            if (!registered) {
                result.put(t, Map.of("registered", false));
                continue;
            }
            if (!enabled) {
                result.put(t, Map.of("registered", true, "available", false,
                    "error", "all adapters disabled after failures, awaiting recovery"));
                continue;
            }

            // Probe the markets this topic's enabled adapters actually support
            // (avoids false negatives for US/HK-only topics probed against CN).
            var probeMarkets = adapters.stream()
                .filter(a -> !disabled.contains(a.name()) && a.topics().contains(topic))
                .flatMap(a -> a.markets().stream())
                .distinct()
                .toList();
            boolean available = false;
            for (var m : probeMarkets) {
                try {
                    var items = fetch(topic, HEALTH_PROBE_CODE, m);
                    if (!items.isEmpty()) { available = true; break; }
                } catch (Exception e) {
                    LOG.debug("Health probe failed for {}@{}: {}", topic, m, e.getMessage());
                }
            }
            result.put(t, available
                ? Map.of("registered", true, "available", true)
                : Map.of("registered", true, "available", false));
        }
        return result;
    }
}
