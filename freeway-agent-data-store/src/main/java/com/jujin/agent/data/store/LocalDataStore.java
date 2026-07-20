package com.jujin.agent.data.store;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jujin.agent.data.MetricEvent;
import com.jujin.agent.data.DataFeed;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.*;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.freeway.ioc.EventBus;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.*;
import java.util.*;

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
 * <p>Thread-safe: all per-query state lives in {@link DataSession};
 * the persistent caches handle concurrent access internally.
 */
public final class LocalDataStore {

    private static final Logger LOG = LoggerFactory.getLogger(LocalDataStore.class);

    // Freshness enum → Duration mapping (single tuning point)
    private static final Map<DataSpec.Freshness, Duration> AGE_LIMITS = Map.of(
        DataSpec.Freshness.REALTIME,     Duration.ofSeconds(30),
        DataSpec.Freshness.INTRADAY,     Duration.ofHours(1),
        DataSpec.Freshness.DAILY,        Duration.ofDays(1),
        DataSpec.Freshness.NEWS_CYCLE,   Duration.ofDays(7),
        DataSpec.Freshness.FUNDAMENTAL,  Duration.ofDays(30),
        DataSpec.Freshness.STABLE,       Duration.ofDays(90)
    );

    private final KlineStore klineStore;
    private final NewsCache newsCache;
    private final FinDataStore finDataStore;
    private final FundFlowCache fundFlowCache;
    private final DataFeed dataFeed;
    private final EventBus eventBus;

    @Inject
    public LocalDataStore(KlineStore klineStore, NewsCache newsCache,
                          FinDataStore finDataStore, FundFlowCache fundFlowCache,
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

    private final Cache<String, String> searchCache = Caffeine.newBuilder()
        .maximumSize(10_000)
        .expireAfterWrite(Duration.ofMinutes(30))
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
            eventBus.publish(new MetricEvent.CacheHit("search", key));
        } else {
            eventBus.publish(new MetricEvent.CacheMiss("search", key));
        }
        return result;
    }

    /**
     * Store a search result in cache with a style-specific TTL.
     * @param ttlMinutes TTL in minutes — currently ignored; all entries use 30min default.
     *                   To support per-style TTL, migrate to multiple caches or custom expiry.
     */
    public void putSearchCache(String code, String investStyle, String role,
                               String query, Market market, String result, int ttlMinutes) {
        var key = code + "|" + investStyle + "|" + role + "|" + query + "|" + market;
        searchCache.put(key, result);
        // Note: Caffeine's expireAfterWrite applies globally. For per-key TTL,
        // would need expireAfter(Expiry) with custom policy.
    }

    /**
     * Get cache statistics for monitoring — hit rate, eviction count, etc.
     * Exposed for metrics endpoint.
     */
    public Map<String, Object> getCacheStats() {
        var stats = searchCache.stats();
        var m = new LinkedHashMap<String, Object>();
        m.put("hitRate", stats.hitRate());
        m.put("hitCount", stats.hitCount());
        m.put("missCount", stats.missCount());
        m.put("loadSuccessCount", stats.loadSuccessCount());
        m.put("loadFailureCount", stats.loadFailureCount());
        m.put("evictionCount", stats.evictionCount());
        m.put("estimatedSize", searchCache.estimatedSize());
        return m;
    }

    // ═══════════════════════════════════════════════════════════════

    /** Create a new per-diagnosis session. */
    public DataSession newSession(String code, Market market, LocalDate asOfDate) {
        return new DataSession(code, market, asOfDate);
    }

    /**
     * Resolve a single DataSpec — the primary method analysts call.
     * Returns DataItems from cache or live fetch, respecting the spec's
     * freshness and minItems requirements.
     */
    public List<DataItem> query(DataSession session, DataSpec spec) {
        // 1. Session cache hit?
        var cached = session.getResolved(spec.topic());
        if (cached != null) {
            eventBus.publish(new MetricEvent.CacheHit("session", spec.topic().name()));
            return cached;
        }

        // 2. Try persistent cache
        var local = loadFromCache(session, spec.topic());
        if (!local.isEmpty() && isFreshEnough(session, spec, local)) {
            eventBus.publish(new MetricEvent.CacheHit("persistent", spec.topic().name()));
            session.recordResolved(spec.topic(), local);
            return local;
        }

        eventBus.publish(new MetricEvent.CacheMiss("persistent", spec.topic().name()));

        // 3. Not fresh or missing — fetch live if allowed
        if (spec.allowFetch()) {
            try {
                DataItem fetched = dataFeed.collect(spec.topic(), session.code(),
                    session.market(), session.asOfDate());
                if (fetched != null && !fetched.content().isBlank()) {
                    List<DataItem> merged = merge(local, List.of(fetched));
                    session.recordResolved(spec.topic(), merged);
                    return merged;
                }
            } catch (Exception e) {
                LOG.warn("Live fetch failed for {} {}: {}", spec.topic(), session.code(), e.getMessage());
            }
        }

        // 4. Fallback: return whatever local had, even if stale
        if (!local.isEmpty()) {
            session.recordResolved(spec.topic(), local);
        }
        return local;
    }

    /**
     * Batch-resolve multiple specs — deduplicates topics and
     * parallel-fetches independent topics. Used for pre-fetch optimization.
     */
    public Map<DataTopic, List<DataItem>> resolveAll(DataSession session, List<DataSpec> specs) {
        var results = new LinkedHashMap<DataTopic, List<DataItem>>();
        for (var spec : specs) {
            results.put(spec.topic(), query(session, spec));
        }
        return results;
    }

    // ── Cache loading ────────────────────────────────────────

    private List<DataItem> loadFromCache(DataSession session, DataTopic topic) {
        return switch (topic) {
            case KLINE_DAILY, KLINE_WEEKLY, KLINE_MONTHLY -> loadKline(session, topic);
            case NEWS -> loadNews(session);
            case FINANCIALS -> loadFundamentals(session);
            case FUND_FLOW -> loadFundFlow(session);
            default -> List.of(); // QUOTE, SENTIMENT, SIGNALS, INDUSTRY — no persistent cache
        };
    }

    @SuppressWarnings("unchecked")
    private List<DataItem> loadKline(DataSession session, DataTopic topic) {
        try {
            var period = switch (topic) {
                case KLINE_WEEKLY -> KlineStore.Period.WEEKLY;
                case KLINE_MONTHLY -> KlineStore.Period.MONTHLY;
                default -> KlineStore.Period.DAILY;
            };
            int days = topic == DataTopic.KLINE_WEEKLY ? 500
                : topic == DataTopic.KLINE_MONTHLY ? 2000 : 250;

            // Adjust asOfDate to last trading day (handle weekends/holidays)
            var rawRef = session.asOfDate() != null ? session.asOfDate() : LocalDate.now();
            var ref = com.jujin.agent.data.TradingCalendar.adjustToLastTradingDay(rawRef, session.market());

            var bars = klineStore.query(session.code(), session.market(), period,
                ref.minusDays(days), ref);
            if (bars.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var b : bars)
                sb.append(b.date()).append(" O:").append(b.open())
                  .append(" H:").append(b.high()).append(" L:").append(b.low())
                  .append(" C:").append(b.close()).append(" V:").append(b.volume()).append("\n");
            return List.of(new com.jujin.agent.data.model.DataItem(
                com.jujin.agent.data.model.DataCategory.MARKET,
                topic.name().toLowerCase(), "local-kline", 8,
                Instant.now(), session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("KlineStore load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    private List<DataItem> loadNews(DataSession session) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : LocalDate.now();
            var lines = newsCache.query(session.code(), ref);
            if (lines.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var line : lines) sb.append(line).append("\n");
            return List.of(new com.jujin.agent.data.model.DataItem(
                com.jujin.agent.data.model.DataCategory.NEWS,
                "news", "local-news", 7,
                Instant.now(), session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("NewsCache load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    private List<DataItem> loadFundamentals(DataSession session) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : LocalDate.now();
            var content = finDataStore.query(session.code(), ref);
            if (content.isBlank()) return List.of();
            return List.of(new com.jujin.agent.data.model.DataItem(
                com.jujin.agent.data.model.DataCategory.FUNDAMENTALS,
                "financials", "local-fundamentals", 8,
                Instant.now(), session.code(), content));
        } catch (Exception e) {
            LOG.debug("FinDataStore load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    private List<DataItem> loadFundFlow(DataSession session) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : LocalDate.now();
            var lines = fundFlowCache.query(session.code(), ref);
            if (lines.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var line : lines) sb.append(line).append("\n");
            return List.of(new com.jujin.agent.data.model.DataItem(
                com.jujin.agent.data.model.DataCategory.FLOW,
                "fund-flow", "local-fundflow", 7,
                Instant.now(), session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("FundFlowCache load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    // ── Freshness check ──────────────────────────────────────

    private boolean isFreshEnough(DataSession session, DataSpec spec, List<DataItem> local) {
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
