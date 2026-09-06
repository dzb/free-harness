package com.jujin.harness.data.bootstrap;

import com.jujin.harness.data.db.DataCollector;
import com.jujin.harness.data.db.FinDataStore;
import com.jujin.harness.data.db.FundFlowCache;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.service.MarketStockListService;
import com.jujin.harness.data.service.WatchlistStore;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 市场数据自动补全服务
 *
 * <p>负责补全诊断所需的所有离线数据：
 * <ul>
 *   <li>股票列表（代码+名称）
 *   <li>K线数据（日线/周线/月线）
 *   <li>基本面数据（PE、PB、ROE等）
 *   <li>资金流向数据
 * </ul>
 */
public final class MarketDataBootstrapService {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataBootstrapService.class);

    private final MarketStockListService stockListService;
    private final DataCollector dataCollector;
    private final WatchlistStore watchlistStore;
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final FundFlowCache fundFlowCache;

    public MarketDataBootstrapService(
        @Inject MarketStockListService stockListService,
        @Inject DataCollector dataCollector,
        @Inject WatchlistStore watchlistStore,
        @Inject KlineStore klineStore,
        @Inject FinDataStore finDataStore,
        @Inject FundFlowCache fundFlowCache
    ) {
        this.stockListService = stockListService;
        this.dataCollector = dataCollector;
        this.watchlistStore = watchlistStore;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.fundFlowCache = fundFlowCache;
    }

    /**
     * 完整数据补全（首次初始化）
     *
     * @param market 市场（当前仅支持CN）
     */
    public void bootstrapAll(Market market) {
        if (market != Market.CN) {
            LOG.warn("Only CN market is supported, got: {}", market);
            return;
        }

        LOG.info("Starting complete data bootstrap for CN market");
        Instant start = Instant.now();

        try {
            // 1. 股票列表（5秒）
            LOG.info("[1/2] Bootstrapping stock list...");
            stockListService.syncToWatchlist(market);

            Set<String> allStocks = watchlistStore.load(market);
            LOG.info("Stock list: {} stocks", allStocks.size());

            // 2. K线数据（5-10分钟）
            LOG.info("[2/2] Bootstrapping K-line data...");
            dataCollector.collectAll();

            Duration elapsed = Duration.between(start, Instant.now());
            LOG.info("Bootstrap completed in {} minutes", elapsed.toMinutes());

            // 显示完成状态
            BootstrapStatus status = getStatus(market);
            LOG.info("Final status: K-line {}/{} ({:.1f}%)",
                status.klineReady(), status.totalStocks(), status.klineProgress());

        } catch (Exception e) {
            LOG.error("Bootstrap failed: {}", e.getMessage(), e);
        }
    }

    /**
     * 增量补全（每日更新）
     *
     * @param market 市场（当前仅支持CN）
     */
    public void bootstrapIncremental(Market market) {
        if (market != Market.CN) {
            LOG.warn("Only CN market is supported, got: {}", market);
            return;
        }

        LOG.info("Starting incremental bootstrap for CN market");

        try {
            // 1. 增量股票列表
            stockListService.incrementalSync(market);

            // 2. 增量K线数据
            dataCollector.collectAll();

            LOG.info("Incremental bootstrap completed");

        } catch (Exception e) {
            LOG.error("Incremental bootstrap failed: {}", e.getMessage(), e);
        }
    }

    /**
     * 获取补全状态
     */
    public BootstrapStatus getStatus(Market market) {
        Set<String> stocks = watchlistStore.load(market);

        if (stocks.isEmpty()) return new BootstrapStatus(0, 0, 0, 0);
        LocalDate today = LocalDate.now();
        int klineCount = 0;
        int fundamentalsCount = 0;
        int fundFlowCount = 0;
        for (String code : stocks) {
            var bars = klineStore.query(code, market, KlineStore.Period.DAILY,
                today.minusDays(400), today);
            if (bars.size() >= 120) klineCount++;
            if (finDataStore.queryHistory(code, today, 90, 16).size() >= 3
                    && finDataStore.latestHasPublishDate(code)) fundamentalsCount++;
            if (fundFlowCache.latestDate(code).isPresent()) fundFlowCount++;
        }

        return new BootstrapStatus(
            stocks.size(),
            klineCount,
            fundamentalsCount,
            fundFlowCount
        );
    }

    /**
     * 检查并自动补全（覆盖率<80%时触发）
     */
    public void checkAndBootstrap(Market market) {
        BootstrapStatus status = getStatus(market);

        LOG.info("Market data status for {}:", market);
        LOG.info("  Stock list: {} stocks", status.totalStocks());
        LOG.info("  K-line: {}/{} ({:.1f}%)",
            status.klineReady(), status.totalStocks(), status.klineProgress());

        if (status.totalStocks() == 0) {
            LOG.warn("No stocks in watchlist, running full bootstrap...");
            bootstrapAll(market);
        } else if (status.klineProgress() < 80.0) {
            LOG.warn("K-line coverage only {:.1f}%, running incremental bootstrap...",
                status.klineProgress());
            bootstrapIncremental(market);
        } else {
            LOG.info("Market data is sufficient: {:.1f}% coverage",
                status.klineProgress());
        }
    }

    public record BootstrapStatus(
        int totalStocks,
        int klineReady,
        int fundamentalsReady,
        int fundFlowReady
    ) {
        public double klineProgress() {
            return totalStocks > 0 ? (klineReady * 100.0) / totalStocks : 0;
        }

        public double fundamentalsProgress() {
            return totalStocks > 0 ? (fundamentalsReady * 100.0) / totalStocks : 0;
        }

        public double fundFlowProgress() {
            return totalStocks > 0 ? (fundFlowReady * 100.0) / totalStocks : 0;
        }

        public boolean isComplete() {
            return klineReady == totalStocks
                && fundamentalsReady == totalStocks
                && fundFlowReady == totalStocks;
        }
    }
}
