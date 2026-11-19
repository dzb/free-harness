package com.jujin.harness.market.store;
import com.jujin.harness.market.collector.DataCollector;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.MetricEvent;
import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.model.DataRequest;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local-first data access layer — cache-or-fetch semantics.
 *
 * <p>For every query:
 * <ol>
 *   <li>Check session cache — already resolved? Return immediately</li>
 *   <li>Check persistent cache — exists and fresh enough? Return it</li>
 *   <li>Fetch live via DataFeed, persist, merge, return</li>
 * </ol>
 *
 * <p>Thread-safe: all per-query state lives in {@link DataFetchSnapshot};
 * the persistent caches handle concurrent access internally.
 */
public final class CachedDataReader {

    private static final Logger LOG = LoggerFactory.getLogger(CachedDataReader.class);

    // Freshness enum → Duration mapping (single tuning point)
    private static final Map<DataRequest.Freshness, Duration> AGE_LIMITS = Map.of(
        DataRequest.Freshness.REALTIME,     Duration.ofSeconds(30),
        DataRequest.Freshness.INTRADAY,     Duration.ofHours(1),
        DataRequest.Freshness.DAILY,        Duration.ofDays(1),
        DataRequest.Freshness.NEWS_CYCLE,   Duration.ofDays(7),
        DataRequest.Freshness.FUNDAMENTAL,  Duration.ofDays(30),
        DataRequest.Freshness.STABLE,       Duration.ofDays(90)
    );

    private final KLineStore klineStore;
    private final NewsCache newsCache;
    private final FundamentalsStore finDataStore;
    private final FundFlowCache fundFlowCache;
    private final DataFeed dataFeed;
    private final EventBus eventBus;

    @Inject
    public CachedDataReader(KLineStore klineStore, NewsCache newsCache,
                          FundamentalsStore finDataStore, FundFlowCache fundFlowCache,
                          DataFeed dataFeed, EventBus eventBus) {
        this.klineStore = klineStore;
        this.newsCache = newsCache;
        this.finDataStore = finDataStore;
        this.fundFlowCache = fundFlowCache;
        this.dataFeed = dataFeed;
        this.eventBus = eventBus;
    }

    // ═══════════════════════════════════════════════════════════════
    // Search cache (TTL varies by investment style, cross-diagnosis)
    // ═══════════════════════════════════════════════════════════════

    /** Cached search result with its own expiry — per-key TTL honored. */
    private record Cached(String text, int ttlMinutes) {}

    /** Per-entry TTL: expires after the entry's own ttlMinutes (not a global constant). */
    private static final class SearchExpiry implements Expiry<String, Cached> {
        @Override public long expireAfterCreate(String key, Cached value, long currentTime) {
            return Duration.ofMinutes(Math.max(1, value.ttlMinutes())).toNanos();
        }
        @Override public long expireAfterUpdate(String key, Cached value, long currentTime, long currentDuration) {
            return currentDuration;
        }
        @Override public long expireAfterRead(String key, Cached value, long currentTime, long currentDuration) {
            return currentDuration;
        }
    }

    private final Cache<String, Cached> searchCache = Caffeine.newBuilder()
        .maximumSize(10_000)
        .expireAfter(new SearchExpiry())
        .recordStats()
        .build();

    /**
     * Look up a cached search result. Returns null if not found or expired.
     * Key format: {@code code|investStyle|role|query|market}
     */
    public String querySearchCache(String code, String investStyle, String role,
                                   String query, Market market) {
        var key = code + "|" + investStyle + "|" + role + "|" + query + "|" + market;
        var result = searchCache.getIfPresent(key);
        if (result != null) {
            eventBus.publishEvent(new MetricEvent.CacheHit("search", key));
            return result.text();
        }
        eventBus.publishEvent(new MetricEvent.CacheMiss("search", key));
        return null;
    }

    /**
     * Store a search result in cache with a style-specific TTL.
     * @param ttlMinutes TTL in minutes — each entry expires on its own TTL.
     */
    public void putSearchCache(String code, String investStyle, String role,
                               String query, Market market, String result, int ttlMinutes) {
        var key = code + "|" + investStyle + "|" + role + "|" + query + "|" + market;
        searchCache.put(key, new Cached(result, ttlMinutes));
    }


    // ═══════════════════════════════════════════════════════════════

    /** Create a new per-diagnosis session. */
    public DataFetchSnapshot newSession(String code, Market market, LocalDate asOfDate) {
        return new DataFetchSnapshot(code, market, asOfDate);
    }

    /**
     * Resolve a single DataRequest — the primary method analysts call.
     * Returns DataItems from cache or live fetch, respecting the spec's
     * freshness and minItems requirements.
     */
    public List<DataItem> query(DataFetchSnapshot session, DataRequest spec) {
        // Backtest/replay mode — persistent cache is authoritative:
        // never freshness-check against "now" nor live-fetch (would leak future data).
        boolean replay = session.asOfDate() != null;

        // 1. Session cache hit?
        var cached = session.getResolved(spec.topic());
        if (cached != null) {
            eventBus.publishEvent(new MetricEvent.CacheHit("session", spec.topic().name()));
            return cached;
        }

        // 2. 原子解析：同一 topic 的并发请求只执行一次 loader（其余线程等待共享结果），
        //    避免 7 分析师并行时重复 live fetch 浪费限流配额。
        return session.computeResolved(spec.topic(), topic -> resolveFromSources(session, spec, replay));
    }

    /** 单次解析：持久化缓存 → 实时抓取 → 陈旧兜底。仅在 computeResolved 的胜出线程内执行。 */
    private List<DataItem> resolveFromSources(DataFetchSnapshot session, DataRequest spec, boolean replay) {
        // 2. Try persistent cache
        var local = loadFromCache(session, spec.topic());
        if (!local.isEmpty() && (replay || isFreshEnough(session, spec, local))) {
            eventBus.publishEvent(new MetricEvent.CacheHit("persistent", spec.topic().name()));
            return local;
        }

        eventBus.publishEvent(new MetricEvent.CacheMiss("persistent", spec.topic().name()));

        // 3. Not fresh or missing — fetch live if allowed
        if (spec.allowFetch() && !replay) {
            try {
                DataItem fetched = dataFeed.collect(spec.topic(), session.code(),
                    session.market(), session.asOfDate());
                if (fetched != null && !fetched.content().isBlank()) {
                    List<DataItem> merged = merge(local, List.of(fetched));
                    return merged;
                }
            } catch (Exception e) {
                LOG.warn("Live fetch failed for {} {}: {}", spec.topic(), session.code(), e.getMessage());
            }
        }

        // 4. Fallback: return whatever local had, even if stale
        return local;
    }

    /**
     * Batch-resolve multiple specs — deduplicates topics and
     * parallel-fetches independent topics (virtual threads).
     */
    public Map<DataTopic, List<DataItem>> resolveAll(DataFetchSnapshot session, List<DataRequest> specs) {
        var byTopic = new LinkedHashMap<DataTopic, DataRequest>();
        for (var spec : specs) byTopic.putIfAbsent(spec.topic(), spec);

        var results = new ConcurrentHashMap<DataTopic, List<DataItem>>();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (var e : byTopic.entrySet()) {
                var topic = e.getKey();
                var spec = e.getValue();
                futures.add(exec.submit(() -> results.put(topic, query(session, spec))));
            }
            for (var f : futures) {
                try { f.get(10, TimeUnit.SECONDS); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                catch (Exception e) { LOG.debug("Data topic fetch timed out or failed: {}", e.toString()); }
            }
        }
        var ordered = new LinkedHashMap<DataTopic, List<DataItem>>();
        for (var topic : byTopic.keySet())
            ordered.put(topic, results.getOrDefault(topic, List.of()));
        return ordered;
    }

    // ── Cache loading ────────────────────────────────────────

    private List<DataItem> loadFromCache(DataFetchSnapshot session, DataTopic topic) {
        return switch (topic) {
            case KLINE_DAILY, KLINE_WEEKLY, KLINE_MONTHLY -> loadKLine(session, topic);
            case NEWS -> loadNews(session);
            case FINANCIALS -> loadFundamentals(session);
            case FUND_FLOW -> loadFundFlow(session);
            default -> List.of(); // QUOTE, SENTIMENT, SIGNALS, INDUSTRY — no persistent cache
        };
    }

    @SuppressWarnings("unchecked")
    private List<DataItem> loadKLine(DataFetchSnapshot session, DataTopic topic) {
        try {
            var period = switch (topic) {
                case KLINE_WEEKLY -> KLineStore.Period.WEEKLY;
                case KLINE_MONTHLY -> KLineStore.Period.MONTHLY;
                default -> KLineStore.Period.DAILY;
            };
            int days = topic == DataTopic.KLINE_WEEKLY ? 500
                : topic == DataTopic.KLINE_MONTHLY ? 2000 : 250;

            // Adjust asOfDate to last trading day (handle weekends/holidays)
            var rawRef = session.asOfDate() != null ? session.asOfDate() : com.jujin.harness.market.TimeUtils.nowCn();
            var ref = com.jujin.harness.market.TradingCalendar.adjustToLastTradingDay(rawRef, session.market());

            var bars = klineStore.query(session.code(), session.market(), period,
                ref.minusDays(days), ref, KLineStore.ADJUST_QFQ); // V2 显式前复权口径
            if (bars.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var b : bars)
                sb.append(b.date()).append(" O:").append(b.open())
                  .append(" H:").append(b.high()).append(" L:").append(b.low())
                  .append(" C:").append(b.close()).append(" V:").append(b.volume()).append("\n");
            // 新鲜度参考 = 末根K线日期（业务数据日期）——与 DataCollector 的 latestDate 判据一致
            var ts = bars.get(bars.size() - 1).date()
                .atStartOfDay(ZoneId.systemDefault()).toInstant();
            return List.of(new DataItem(
                com.jujin.harness.market.model.DataCategory.MARKET,
                topic.name().toLowerCase(), "local-kline", 8,
                ts, session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("KLineStore load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    private List<DataItem> loadNews(DataFetchSnapshot session) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : com.jujin.harness.market.TimeUtils.nowCn();
            var lines = newsCache.query(session.code(), ref);
            if (lines.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var line : lines) sb.append(line).append("\n");
            return List.of(new DataItem(
                com.jujin.harness.market.model.DataCategory.NEWS,
                "news", "local-news", 7,
                newsCache.latestTs(session.code()).orElse(Instant.now()), session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("NewsCache load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    private List<DataItem> loadFundamentals(DataFetchSnapshot session) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : com.jujin.harness.market.TimeUtils.nowCn();
            var content = finDataStore.query(session.code(), ref);
            if (content.isBlank()) return List.of();
            return List.of(new DataItem(
                com.jujin.harness.market.model.DataCategory.FUNDAMENTALS,
                "financials", "local-fundamentals", 8,
                finDataStore.latestFetchedAt(session.code()).orElse(Instant.now()), session.code(), content));
        } catch (Exception e) {
            LOG.debug("FundamentalsStore load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    private List<DataItem> loadFundFlow(DataFetchSnapshot session) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : com.jujin.harness.market.TimeUtils.nowCn();
            var lines = fundFlowCache.query(session.code(), ref);
            if (lines.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var line : lines) sb.append(line).append("\n");
            return List.of(new DataItem(
                com.jujin.harness.market.model.DataCategory.FLOW,
                "fund-flow", "local-fundflow", 7,
                fundFlowCache.latestTs(session.code()).orElse(Instant.now()), session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("FundFlowCache load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    // ── Freshness check ──────────────────────────────────────

    private boolean isFreshEnough(DataFetchSnapshot session, DataRequest spec, List<DataItem> local) {
        if (local.isEmpty()) return false;
        if (spec.minItems() > 0 && local.size() < spec.minItems()) return false;

        // Check: was data fetched recently enough?
        var resolvedAt = session.getResolvedAt(spec.topic());
        if (resolvedAt == null) {
            // Never fetched in this session — check content timestamp
            var maxTs = local.stream()
                .map(DataItem::timestamp)
                .max(Comparator.naturalOrder())
                .orElse(Instant.EPOCH);
            resolvedAt = maxTs;
        }

        var limit = AGE_LIMITS.getOrDefault(spec.freshness(), Duration.ofDays(1));
        return Duration.between(resolvedAt, Instant.now()).compareTo(limit) <= 0;
    }

    private static List<DataItem> merge(List<DataItem> local, List<DataItem> fetched) {
        if (local.isEmpty()) return fetched;
        if (fetched.isEmpty()) return local;
        // Prefer fetched items when content differs (they're fresher)
        var result = new ArrayList<>(fetched);
        for (var item : local) {
            boolean alreadyPresent = result.stream()
                .anyMatch(f -> f.source().equals(item.source()));
            if (!alreadyPresent) result.add(item);
        }
        return result;
    }
}
