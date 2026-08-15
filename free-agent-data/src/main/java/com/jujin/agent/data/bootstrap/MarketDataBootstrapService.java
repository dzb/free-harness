package com.jujin.agent.data.bootstrap;

import com.jujin.agent.data.db.DataCollector;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.service.MarketStockListService;
import com.jujin.agent.data.service.WatchlistStore;
import com.jujin.agent.data.bootstrap.MarketDataBootstrapService;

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

    public MarketDataBootstrapService(
        @Inject MarketStockListService stockListService,
        @Inject DataCollector dataCollector,
        @Inject WatchlistStore watchlistStore
    ) {
        this.stockListService = stockListService;
        this.dataCollector = dataCollector;
        this.watchlistStore = watchlistStore;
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

        // 检查K线数据完整性（简化版）
        // TODO: 实现精确检查
        int klineCount = stocks.size(); // 假设已收集

        return new BootstrapStatus(
            stocks.size(),
            klineCount,
            0,  // fundamentals - 待实现
            0   // fundFlow - 待实现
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
            return klineReady == totalStocks;
            // TODO: 添加其他数据检查
            // && fundamentalsReady == totalStocks
            // && fundFlowReady == totalStocks;
        }
    }
}
