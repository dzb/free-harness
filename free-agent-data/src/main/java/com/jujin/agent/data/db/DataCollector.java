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

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TencentKLineClient;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.WatchlistStore;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Periodically collects K-line data via {@link DataFeed} (multi-source failover).
 * Incremental: only collects stocks whose latest stored bar is older than the cutoff.
 * Publishes progress events to EventBus when available.
 */
public final class DataCollector {

    private static final Logger LOG = LoggerFactory.getLogger(DataCollector.class);

    /** CN 日线历史起点（qfq 前复权有效窗口）— 与存量深度一致，且避开
     *  长期高分红股前复权历史被摊薄为负价的区间。 */
    public static final LocalDate KLINE_HISTORY_SINCE = LocalDate.of(2019, 12, 1);

    private final DataFeed dataFeed;
    private final KlineStore repo;
    private final TencentKLineClient tencentKLineClient;
    private final WatchlistStore watchlistStore;
    private final StockInfoIndex stockInfoIndex;
    private final EventBus eventBus;

    public DataCollector(DataFeed dataFeed, KlineStore repo, TencentKLineClient tencentKLineClient,
                         WatchlistStore watchlistStore, StockInfoIndex stockInfoIndex) {
        this(dataFeed, repo, tencentKLineClient, watchlistStore, stockInfoIndex, null);
    }

    public DataCollector(DataFeed dataFeed, KlineStore repo, TencentKLineClient tencentKLineClient,
                         WatchlistStore watchlistStore, StockInfoIndex stockInfoIndex, EventBus eventBus) {
        this.dataFeed = Objects.requireNonNull(dataFeed, "dataFeed");
        this.repo = Objects.requireNonNull(repo, "repo");
        this.tencentKLineClient = Objects.requireNonNull(tencentKLineClient, "tencentKLineClient");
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
                    int n = collectIncremental(code);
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
                    int n = collectIncremental(code);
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
     * Fetch and store K-line for a single stock.
     *
     * <p>窗口与写入契约（CN 日线）：唯一写入方 = {@link TencentKLineClient}
     * 前复权（qfq）全量分段直写，口径 QFQ；qfq 无成交额字段，
     * 写入前与存量 amount 合并保留。随后增量派生周/月线。
     * US/HK 走 DataFeed 适配器实时拉取（无历史落库）。
     */
    int collectIncremental(String code) throws IOException {
        Market market = Market.detect(code);
        if (market == Market.CN) {
            // fetchQfq 内部捕获网络异常，不抛受检异常
            var bars = tencentKLineClient.fetchQfq(code, KLINE_HISTORY_SINCE, LocalDate.now());
            if (bars == null || bars.isEmpty()) return 0;
            var amounts = repo.amountMap(code, Market.CN, KlineStore.Period.DAILY);
            var merged = mergeAmounts(bars, amounts);
            int n = repo.upsert(merged, code, Market.CN, KlineStore.Period.DAILY, KlineStore.ADJUST_QFQ);
            PeriodKlineDeriver.derive(repo, code,
                LocalDate.now().minusDays(PeriodKlineDeriver.INCREMENTAL_WINDOW_DAYS), LocalDate.now());
            return n;
        }
        // US/HK — 按需实时拉取
        var item = dataFeed.collect(DataTopic.KLINE_DAILY, code, market);
        return (item != null && item.content() != null && !item.content().isEmpty()) ? 1 : 0;
    }

    /** 腾讯 qfq 无成交额 — 用存量 amount 补齐（同日期），新日期 amount=0。 */
    private static List<KLineBar> mergeAmounts(List<? extends KLineBar> bars,
                                               java.util.Map<LocalDate, BigDecimal> amounts) {
        var out = new ArrayList<KLineBar>(bars.size());
        for (var b : bars) {
            var old = amounts.get(b.date());
            if (old != null && old.signum() > 0) {
                out.add(new KlineStore.Bar(b.date(), b.open(), b.high(), b.low(), b.close(), b.volume(), old));
            } else {
                out.add(b);
            }
        }
        return out;
    }

    /**
     * Collect K-line for a single stock. Returns bars upserted.
     */
    public int collectOne(String code) throws IOException {
        return collectIncremental(code);
    }

    public void watch(String code) {
        Set<String> current = new java.util.HashSet<>(watchlist());
        if (current.add(code)) watchlistStore.save(Market.CN, current);
    }

    public Set<String> watchlist() { return watchlistStore.load(Market.CN); }
}
