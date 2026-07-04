package com.jujin.agent.data.store;

import com.jujin.agent.data.DataFeed;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.*;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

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
    private final FundamentalsCache fundamentalsCache;
    private final FundFlowCache fundFlowCache;
    private final DataFeed dataFeed;

    @Inject
    public LocalDataStore(KlineStore klineStore, NewsCache newsCache,
                          FundamentalsCache fundamentalsCache, FundFlowCache fundFlowCache,
                          DataFeed dataFeed) {
        this.klineStore = klineStore;
        this.newsCache = newsCache;
        this.fundamentalsCache = fundamentalsCache;
        this.fundFlowCache = fundFlowCache;
        this.dataFeed = dataFeed;
    }

    // ═══════════════════════════════════════════════════════════════
    // Search cache (TTL varies by investment style, cross-diagnosis)
    // ═══════════════════════════════════════════════════════════════

    private record SearchEntry(String result, Instant expiresAt) {}
    private final ConcurrentHashMap<String, SearchEntry> searchCache = new ConcurrentHashMap<>();

    /**
     * Look up a cached search result. Returns null if not found or expired.
     * Key format: {@code code|investStyle|role|query|market}
     */
    public String querySearchCache(String code, String investStyle, String role,
                                   String query, Market market) {
        var key = code + "|" + investStyle + "|" + role + "|" + query + "|" + market;
        var entry = searchCache.get(key);
        if (entry == null) return null;
        if (Instant.now().isAfter(entry.expiresAt())) {
            searchCache.remove(key);
            return null;
        }
        return entry.result();
    }

    /**
     * Store a search result in cache with a style-specific TTL.
     * @param ttlMinutes TTL in minutes — use {@code InvestStyleProfile.searchCacheTtlMinutes()}
     */
    public void putSearchCache(String code, String investStyle, String role,
                               String query, Market market, String result, int ttlMinutes) {
        var key = code + "|" + investStyle + "|" + role + "|" + query + "|" + market;
        searchCache.put(key, new SearchEntry(result, Instant.now().plus(Duration.ofMinutes(ttlMinutes))));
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
        if (cached != null) return cached;

        // 2. Try persistent cache
        var local = loadFromCache(session, spec.topic());
        if (!local.isEmpty() && isFreshEnough(session, spec, local)) {
            session.recordResolved(spec.topic(), local);
            return local;
        }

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
            case KLINE, WEEKLY_KLINE, MONTHLY_KLINE -> loadKline(session, topic);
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
                case WEEKLY_KLINE -> KlineStore.Period.WEEKLY;
                case MONTHLY_KLINE -> KlineStore.Period.MONTHLY;
                default -> KlineStore.Period.DAILY;
            };
            int days = topic == DataTopic.WEEKLY_KLINE ? 500
                : topic == DataTopic.MONTHLY_KLINE ? 2000 : 250;
            var ref = session.asOfDate() != null ? session.asOfDate() : LocalDate.now();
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
            var content = fundamentalsCache.query(session.code(), ref);
            if (content.isBlank()) return List.of();
            return List.of(new com.jujin.agent.data.model.DataItem(
                com.jujin.agent.data.model.DataCategory.FUNDAMENTALS,
                "financials", "local-fundamentals", 8,
                Instant.now(), session.code(), content));
        } catch (Exception e) {
            LOG.debug("FundamentalsCache load failed for {}: {}", session.code(), e.getMessage());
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
