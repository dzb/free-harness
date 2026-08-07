package com.jujin.agent.data.db;

import com.jujin.agent.data.DiagnosticContext;
import com.jujin.agent.data.MetricEvent;
import com.jujin.agent.data.AgentEvent;
import com.jujin.agent.data.DataFeed;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.freeway.ioc.EventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.WatchlistStore;

import java.io.IOException;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Set;

/**
 * Periodically collects K-line data via {@link DataFeed} (multi-source failover).
 * Incremental: only collects stocks whose latest stored bar is older than the cutoff.
 * Publishes progress events to EventBus when available.
 */
public final class DataCollector {

    private static final Logger LOG = LoggerFactory.getLogger(DataCollector.class);

    private final DataFeed dataFeed;
    private final KlineStore repo;
    private final WatchlistStore watchlistStore;
    private final StockInfoIndex stockInfoIndex;
    private final EventBus eventBus;

    public DataCollector(DataFeed dataFeed, KlineStore repo, WatchlistStore watchlistStore,
                         StockInfoIndex stockInfoIndex) {
        this(dataFeed, repo, watchlistStore, stockInfoIndex, null);
    }

    public DataCollector(DataFeed dataFeed, KlineStore repo, WatchlistStore watchlistStore,
                         StockInfoIndex stockInfoIndex, EventBus eventBus) {
        this.dataFeed = Objects.requireNonNull(dataFeed, "dataFeed");
        this.repo = Objects.requireNonNull(repo, "repo");
        this.watchlistStore = Objects.requireNonNull(watchlistStore, "watchlistStore");
        this.stockInfoIndex = Objects.requireNonNull(stockInfoIndex, "stockInfoIndex");
        this.eventBus = eventBus;
    }

    /** Collect K-line for all CN stocks — only fetches if stale (>3 days). */
    public int collectAll() {
        var stocks = new java.util.HashSet<>(stockInfoIndex.allCnCodes());
        return collectIfStale(stocks, 3);
    }

    /** Collect K-line for watchlist only. */
    public int collectWatchlist() { return collectFromCodes(watchlist()); }

    /** Collect K-line for a given set of stocks. Only fetches if stale (collectIncremental). */
    private int collectFromCodes(Set<String> stocks) {
        DiagnosticContext.put("task", "data-collection");
        try {
            long startTime = System.currentTimeMillis();
            if (eventBus != null) eventBus.publish(new AgentEvent.DataCollectStarted(stocks.size()));
            int total = 0, i = 0;
            for (String code : stocks) {
                try {
                    int n = collectIncremental(code, 300);
                    if (n > 0 && stocks.size() > 100) Thread.sleep(50); // throttle full-market runs
                    total += n;
                    i++;
                    if (eventBus != null) eventBus.publish(
                        new AgentEvent.DataCollectProgress(code, i, stocks.size(), null));
                } catch (Exception e) {
                    LOG.warn("Failed to collect K-line for {}", code, e);
                    if (eventBus != null)
                        eventBus.publish(new AgentEvent.DataCollectFailed(
                            "采集 " + code + " 失败: " + e.getMessage()));
                }
            }
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Collected {} K-line bars across {} stocks in {}ms", total, stocks.size(), durationMs);
            if (eventBus != null) {
                eventBus.publish(new AgentEvent.DataCollectDone(total, stocks.size()));
                eventBus.publish(new MetricEvent.DataCollectionComplete(stocks.size(), durationMs));
            }
            return total;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    /**
     * Collect K-line only for stocks whose latest stored bar is older than
     * {@code maxAgeDays}. Skips stocks that are already fresh, avoiding mootdx
     * TCP connections for them.
     *
     * @param maxAgeDays  max allowed age in calendar days (e.g. 1 = skip if
     *                    we have data from yesterday or today)
     * @return total bars upserted
     */
    public int collectIfStale(int maxAgeDays) {
        return collectIfStale(watchlist(), maxAgeDays);
    }

    /** Collect K-line only for stocks whose latest bar is older than maxAgeDays. */
    public int collectIfStale(Set<String> stocks, int maxAgeDays) {
        DiagnosticContext.put("task", "data-collection-stale");
        try {
            long startTime = System.currentTimeMillis();
            LocalDate cutoff = LocalDate.now().minusDays(maxAgeDays);
            if (eventBus != null) eventBus.publish(new AgentEvent.DataCollectStarted(stocks.size()));
            int total = 0, i = 0, skipped = 0;
            for (String code : stocks) {
                try {
                    var latest = repo.latestDate(StockIdentity.of(code, Market.detect(code)));
                    if (latest.isPresent() && latest.get().isAfter(cutoff)) {
                        skipped++;
                        i++;
                        continue; // fresh enough, skip
                    }
                    int n = collectIncremental(code, 300);
                    total += n;
                    i++;
                    if (eventBus != null) eventBus.publish(
                        new AgentEvent.DataCollectProgress(code, i, stocks.size(), null));
                } catch (Exception e) {
                    LOG.warn("Failed to collect K-line for {}", code, e);
                    if (eventBus != null)
                        eventBus.publish(new AgentEvent.DataCollectFailed(
                            "采集 " + code + " 失败: " + e.getMessage()));
                }
            }
            long durationMs = System.currentTimeMillis() - startTime;
            LOG.info("Stale collect: {} fresh/skipped, {} bars from {} stocks, {}ms",
                skipped, total, stocks.size(), durationMs);
            if (eventBus != null) {
                eventBus.publish(new AgentEvent.DataCollectDone(total, stocks.size()));
                eventBus.publish(new MetricEvent.DataCollectionComplete(stocks.size(), durationMs));
            }
            return total;
        } finally {
            DiagnosticContext.remove("task");
        }
    }

    /**
     * Fetch and store K-line for a single stock via {@link DataFeed} failover chain.
     * All matching adapters (DbKLine→Sina→Yahoo→Mootdx) run in parallel;
     * each adapter that fetches successfully also persists to KlineStore.
     * Health tracker auto-disables failed adapters after 3 consecutive failures,
     * re-enabling every 5 minutes for recovery probes.
     */
    int collectIncremental(String code, int maxBars) throws IOException {
        Market market = Market.detect(code);
        // DataFeed runs all matching K-line adapters in parallel (Db→Sina→Yahoo→Mootdx).
        // Each adapter that fetches successfully persists to KlineStore internally.
        // Health tracker auto-disables failed sources after 3 consecutive failures,
        // re-enabling every 5 minutes for recovery probes.
        var item = dataFeed.collect(DataTopic.KLINE_DAILY, code, market);
        return (item != null && item.content() != null && !item.content().isEmpty()) ? 1 : 0;
    }

    /**
     * Collect K-line for a single stock. Returns bars upserted.
     */
    public int collectOne(String code) throws IOException {
        return collectIncremental(code, 300);
    }

    public void watch(String code) {
        Set<String> current = new java.util.HashSet<>(watchlist());
        if (current.add(code)) watchlistStore.save(Market.CN, current);
    }

    public Set<String> watchlist() { return watchlistStore.load(Market.CN); }
}
