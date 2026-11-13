package com.jujin.harness.market;

import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.spi.SourceAdapter;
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

    /** 适配器清单 — 2.0.0 装配规则：addDeferred 的扩展点在 deferred drain 期才完整，
     *  eager List 构造参数会被拒（partial view）。Supplier 延迟到首次使用时读取。 */
    private final java.util.function.Supplier<List<SourceAdapter>> adaptersSupplier;
    private volatile List<SourceAdapter> adaptersSnapshot;

    /** 适配器清单 — 惰性解析：容器启动完成前 SourceAdapter 扩展点还在发布，
     *  2.0.0 拒绝 eager List 注入（partial view），首次使用时才读取并缓存。 */
    private List<SourceAdapter> adapters() {
        List<SourceAdapter> snapshot = adaptersSnapshot;
        if (snapshot == null) {
            synchronized (this) {
                snapshot = adaptersSnapshot;
                if (snapshot == null) {
                    snapshot = List.copyOf(adaptersSupplier.get());
                    adaptersSnapshot = snapshot;
                }
            }
        }
        return snapshot;
    }
    /** Adapter names disabled by health tracker. */
    private final Set<String> disabled = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, FailureRecord> failures = new ConcurrentHashMap<>();
    private final ScheduledExecutorService recoveryScheduler;

    /** 测试便捷构造：给确定清单（惰性包装，不影响 2.0.0 装配语义）。 */
    public DataFeed(List<SourceAdapter> adapters) {
        this(() -> adapters);
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public DataFeed(java.util.function.Supplier<List<SourceAdapter>> adaptersSupplier) {
        this.adaptersSupplier = adaptersSupplier;
        this.recoveryScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "datafeed-recovery");
            t.setDaemon(true);
            return t;
        });
        this.recoveryScheduler.scheduleAtFixedRate(
            this::recoverAdapters, 1, RECOVERY_INTERVAL.toMinutes(), TimeUnit.MINUTES);
    }

    /** 停机钩子: 释放恢复调度线程（daemon 兜底之外的正经关闭, 审计 F-8）。 */
    public void shutdown() {
        recoveryScheduler.shutdownNow();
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
        for (var a : adapters()) {
            if (disabled.contains(a.name())) {
                disabled.remove(a.name());
                LOG.info("Adapter [{}] re-enabled for recovery probe", a.name());
            }
        }
    }

    /** Get a snapshot of adapter health for diagnostics. */
    public Map<String, Object> adapterHealth() {
        var result = new LinkedHashMap<String, Object>();
        for (var a : adapters()) {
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
    /** 单 topic 并行采集总预算（秒）。 */
    static final int COLLECT_BUDGET_SECONDS = 12;

    public DataItem collect(DataTopic topic, String code, Market market, LocalDate asOfDate) {
        var candidates = adapters().stream()
            .filter(a -> !disabled.contains(a.name()) && a.topics().contains(topic) && a.markets().contains(market))
            .toList();
        if (candidates.isEmpty()) return TopicNormalizer.normalize(topic, List.of());

        var allItems = new ArrayList<DataItem>();
        // 审计 F-4：旧实现 try-with-resources 关不掉挂死的 fetch，且 future.get 超时后
        // 不取消 — "5s" 预算形同虚设（close() 无限等所有适配器跑完），TimeoutException
        // 被静默吞掉。现改为手动管理：整体预算 deadline、逐 future 按剩余时间 get、
        // 超时 cancel(true) 中断适配器、停机限时 awaitTermination。
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var futures = new ArrayList<java.util.concurrent.Future<List<DataItem>>>();
            for (var a : candidates) {
                futures.add(exec.submit(() -> {
                    try {
                        var items = a.fetch(topic, code, market, asOfDate);
                        recordSuccess(a);
                        return items;
                    } catch (Exception e) {
                        // 限流（429 等）是暂时信号，不计入熔断计数 — 退避后通常可恢复
                        if (e instanceof com.jujin.harness.market.spi.RateLimitedException) {
                            LOG.debug("{} rate-limited for {}@{}: {}", a.name(), code, market, e.getMessage());
                        } else {
                            recordFailure(a);
                            LOG.warn("{} failed for {}@{}: {}", a.name(), code, market, e.getMessage());
                        }
                        return List.<DataItem>of();
                    }
                }));
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(COLLECT_BUDGET_SECONDS);
            for (var f : futures) {
                try {
                    long remain = deadline - System.nanoTime();
                    allItems.addAll(f.get(Math.max(remain, 0), TimeUnit.NANOSECONDS));
                } catch (java.util.concurrent.TimeoutException te) {
                    f.cancel(true);
                    LOG.warn("collect {}@{} exceeded {}s budget — timed-out adapters cancelled",
                        topic, code, COLLECT_BUDGET_SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    // per-adapter 的失败已在任务内记录并降级为空；ExecutionException 不重复计
                }
            }
        } finally {
            exec.shutdownNow();
            try {
                if (!exec.awaitTermination(15, TimeUnit.SECONDS)) {
                    LOG.warn("collect {}@{}: adapters still running after budget (stuck fetch)",
                        topic, code);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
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
        for (var a : adapters()) {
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
                if (e instanceof com.jujin.harness.market.spi.RateLimitedException) {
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

    /** 健康快照 TTL（审计 F-33：旧实现每次 /api/health/all 都串行真实探测全部 topic×市场 —
     *  分钟级挂请求、占各源限流桶、并给适配器记失败/拉低健康度）。 */
    private static final long HEALTH_TTL_MS = 60_000;
    private volatile Map<String, Object> healthSnapshot;
    private volatile long healthSnapshotAt;

    /**
     * Health check — two-tier:
     * <ol>
     *   <li>Is at least one (enabled) adapter registered for this topic?</li>
     *   <li>Did the probe fetch return data?</li>
     * </ol>
     *
     * <p>结果带 60s TTL：窗口内复用上次快照，不重复外呼。并发首探可能双跑一次，
     * 可接受（不为其持锁 — 探测本身可能是分钟级）。
     */
    public Map<String, Object> healthCheck() {
        var snap = healthSnapshot;
        if (snap != null && System.currentTimeMillis() - healthSnapshotAt < HEALTH_TTL_MS) {
            return snap;
        }
        var fresh = healthProbe();
        healthSnapshot = fresh;
        healthSnapshotAt = System.currentTimeMillis();
        return fresh;
    }

    private Map<String, Object> healthProbe() {
        var result = new LinkedHashMap<String, Object>();
        for (var topic : DataTopic.values()) {
            String t = topic.name();
            var enabled = adapters().stream()
                .anyMatch(a -> !disabled.contains(a.name()) && a.topics().contains(topic));
            var registered = adapters().stream()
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
            var probeMarkets = adapters().stream()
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
