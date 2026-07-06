package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.WatchlistStore;
import com.jujin.agent.data.db.DataCollector;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 批量诊断服务 — 诊断所有股票×所有风格，为推荐系统提供数据
 */
public class BatchDiagnosisService {

    private static final Logger LOG = LoggerFactory.getLogger(BatchDiagnosisService.class);

    private final AnalyseGraph analyseGraph;
    private final DiagnosisStoreV2 diagnosisStore;
    private final WatchlistStore watchlistStore;
    private final DataCollector dataCollector;

    private static final List<String> INVEST_STYLES = List.of(
        "valueContrarian", "momentum", "garp", "quant"
    );

    public BatchDiagnosisService(
        @Inject AnalyseGraph analyseGraph,
        @Inject DiagnosisStoreV2 diagnosisStore,
        @Inject WatchlistStore watchlistStore,
        @Inject DataCollector dataCollector
    ) {
        this.analyseGraph = analyseGraph;
        this.diagnosisStore = diagnosisStore;
        this.watchlistStore = watchlistStore;
        this.dataCollector = dataCollector;
    }

    /**
     * 批量诊断全部股票×全部风格
     */
    public void diagnoseAllStocksAllStyles(Market market) {
        if (market != Market.CN) {
            LOG.warn("Only CN market diagnosis is supported");
            return;
        }

        Set<String> stocks = watchlistStore.load(market);
        if (stocks.isEmpty()) {
            LOG.warn("No stocks in watchlist for market: {}", market);
            return;
        }

        // 诊断前采集数据
        LOG.info("Ensuring data completeness before diagnosis...");
        try { dataCollector.collectAll(); } catch (Exception e) { LOG.warn("Data collect failed: {}", e.getMessage()); }

        int totalTasks = stocks.size() * INVEST_STYLES.size();
        LOG.info("Batch diagnosis: {} stocks × {} styles = {} tasks", stocks.size(), INVEST_STYLES.size(), totalTasks);

        long start = System.currentTimeMillis();
        AtomicInteger completed = new AtomicInteger(0);
        AtomicInteger skipped = new AtomicInteger(0);
        AtomicInteger failed = new AtomicInteger(0);

        ExecutorService executor = Executors.newFixedThreadPool(5);

        for (String code : stocks) {
            for (String style : INVEST_STYLES) {
                executor.submit(() -> {
                    try {
                        if (diagnosisStore.existsToday(code, market, style)) {
                            skipped.incrementAndGet();
                            completed.incrementAndGet();
                            return;
                        }
                        DiagnosisResult result = analyseGraph.diagnose(code, market, null, style);
                        diagnosisStore.save(result, market, style);
                        completed.incrementAndGet();
                        int c = completed.get();
                        if (c % 100 == 0) LOG.info("Progress: {}/{}", c, totalTasks);
                    } catch (Exception e) {
                        failed.incrementAndGet();
                        completed.incrementAndGet();
                        LOG.error("Failed to diagnose: {}", e.getMessage());
                    }
                });
            }
        }

        executor.shutdown();
        try { executor.awaitTermination(24, TimeUnit.HOURS); }
        catch (InterruptedException e) { executor.shutdownNow(); Thread.currentThread().interrupt(); }

        long elapsed = System.currentTimeMillis() - start;
        LOG.info("Batch diagnosis done: {}/{} tasks in {}s (skipped: {}, failed: {})",
            completed.get(), totalTasks, elapsed / 1000, skipped.get(), failed.get());
    }

    /**
     * 获取诊断状态
     */
    public BatchStatus getStatus(Market market) {
        Set<String> stocks = watchlistStore.load(market);
        int total = stocks.size() * INVEST_STYLES.size();
        int done = 0;
        for (String code : stocks) {
            for (String style : INVEST_STYLES) {
                if (diagnosisStore.existsToday(code, market, style)) done++;
            }
        }
        return new BatchStatus(stocks.size(), INVEST_STYLES.size(), total, done, total - done);
    }

    public record BatchStatus(int stocks, int styles, int total, int done, int pending) {
        public double progress() { return total > 0 ? (done * 100.0) / total : 0; }
    }
}
