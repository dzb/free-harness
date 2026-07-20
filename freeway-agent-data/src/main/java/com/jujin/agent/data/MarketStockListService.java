package com.jujin.agent.data;

import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 市场股票列表服务
 *
 * <p>负责获取市场全部股票列表，补全到自选股池
 */
public final class MarketStockListService {

    private static final Logger LOG = LoggerFactory.getLogger(MarketStockListService.class);

    private final WatchlistStore watchlistStore;
    private final Path appDir;

    public MarketStockListService(
        @Inject WatchlistStore watchlistStore,
        @Inject("appDir") Path appDir
    ) {
        this.watchlistStore = watchlistStore;
        this.appDir = appDir;
    }

    /**
     * 从文件加载股票列表
     */
    public List<String> loadFromFile(Market market) {
        String filename = switch (market) {
            case CN -> "stocks-cn.txt";
            case US -> "stocks-us.txt";
            case HK -> "stocks-hk.txt";
        };

        Path file = appDir.resolve(filename);
        if (!Files.exists(file)) {
            LOG.warn("Stock list file not found: {}", file);
            return Collections.emptyList();
        }

        try {
            List<String> stocks = Files.readAllLines(file).stream()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .collect(Collectors.toList());

            LOG.info("Loaded {} stocks from {}", stocks.size(), filename);
            return stocks;

        } catch (Exception e) {
            LOG.error("Failed to load stock list from file: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * 同步到自选股池（全量）
     */
    public void syncToWatchlist(Market market) {
        List<String> allStocks = loadFromFile(market);

        if (allStocks.isEmpty()) {
            LOG.error("No stocks found for market: {}", market);
            return;
        }

        // 获取当前自选股
        Set<String> current = watchlistStore.load(market);

        // 计算新增
        Set<String> newStocks = new HashSet<>(allStocks);
        newStocks.removeAll(current);

        // 合并并保存
        current.addAll(allStocks);
        watchlistStore.save(market, current);

        LOG.info("Synced {} stocks to watchlist for {} (new: {}, total: {})",
            allStocks.size(), market, newStocks.size(), current.size());
    }

    /**
     * 增量更新（仅添加新股票）
     */
    public void incrementalSync(Market market) {
        List<String> allStocks = loadFromFile(market);

        if (allStocks.isEmpty()) return;

        Set<String> current = watchlistStore.load(market);
        Set<String> newStocks = new HashSet<>(allStocks);
        newStocks.removeAll(current);

        if (newStocks.isEmpty()) {
            LOG.info("No new stocks for {}", market);
            return;
        }

        // 只添加新股票
        current.addAll(newStocks);
        watchlistStore.save(market, current);

        LOG.info("Added {} new stocks to watchlist for {}", newStocks.size(), market);
    }

    /**
     * 获取统计信息
     */
    public StockListStats getStats(Market market) {
        Set<String> watchlist = watchlistStore.load(market);
        List<String> allMarket = loadFromFile(market);

        return new StockListStats(
            allMarket.size(),
            watchlist.size(),
            allMarket.size() - watchlist.size()
        );
    }

    /**
     * 检查并自动补全（覆盖率<90%时）
     */
    public void checkAndSync(Market market) {
        StockListStats stats = getStats(market);

        LOG.info("Watchlist stats for {}: {} in watchlist, {} in market, coverage: {:.1f}%",
            market, stats.inWatchlist, stats.totalInMarket, stats.coverage());

        if (stats.coverage() < 90.0) {
            LOG.warn("Watchlist coverage only {:.1f}%, syncing...", stats.coverage());
            syncToWatchlist(market);
        } else {
            LOG.info("Watchlist coverage is sufficient: {:.1f}%", stats.coverage());
        }
    }

    public record StockListStats(
        int totalInMarket,
        int inWatchlist,
        int missing
    ) {
        public double coverage() {
            return totalInMarket > 0
                ? (inWatchlist * 100.0) / totalInMarket
                : 0;
        }
    }
}
