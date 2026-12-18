package com.jujin.harness.app.backtest;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.backtest.report.BacktestResultWriter;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.UniverseHistoryStore;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorCache;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.plugin.StrategyProvider;
import com.jujin.harness.strategy.policy.TradingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/** 最新 P1 独立回归：MultiBacktest panelEnabled=false/true 的 scoringDates/panelTasks/panelDone。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6FinalP1AppRegressionTest {

    private static final List<String> KEYS = List.of(
        "harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir", "factor.panel.enabled");

    @TempDir
    Path dir;

    private final Map<String, String> oldProps = new LinkedHashMap<>();
    private Database db;
    private KLineStore kline;
    private AdjustmentFactorStore factorStore;
    private FundamentalsStore fin;
    private StockInfoIndex index;
    private SectorHeatService sector;
    private FactorEngine factorEngine;

    @BeforeEach
    void setUp() throws Exception {
        for (String k : KEYS) oldProps.put(k, System.getProperty(k));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("factor.panel.enabled", "false");
        Files.createDirectories(DataLayout.cacheDir());
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("p1-app.db") + "?busy_timeout=10000", "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        kline = new KLineStore(db, factorStore);
        fin = new FundamentalsStore(db);
        index = new StockInfoIndex(null, new UniverseHistoryStore(db));
        sector = new SectorHeatService();
        var news = new NewsCache(dir.resolve("cache"));
        var flow = new FundFlowCache(dir.resolve("cache"));
        factorEngine = new FactorEngine(kline, fin, flow, news, sector, null, null);
    }

    @AfterEach
    void tearDown() {
        FactorCache.GLOBAL.clear();
        if (db != null) db.close();
        for (var e : oldProps.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static List<LocalDate> tradingDaysStarting(LocalDate from, int n) {
        var out = new ArrayList<LocalDate>();
        for (LocalDate d = from; out.size() < n; d = d.plusDays(1)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(d);
        }
        return out;
    }

    private static List<LocalDate> tradingDaysEnding(LocalDate asOf, int n) {
        var out = new ArrayList<LocalDate>();
        for (LocalDate d = asOf; out.size() < n; d = d.minusDays(1)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(0, d);
        }
        return out;
    }

    private static final class StubStrategy implements TradingStrategy {
        private final String id;
        private final int refresh;
        private final int lag;
        StubStrategy(String id, int refresh, int lag) {
            this.id = id;
            this.refresh = refresh;
            this.lag = lag;
        }
        @Override public String strategyId() { return id; }
        @Override public int scoreRefreshInterval() { return refresh; }
        @Override public int publishLagDays() { return lag; }
        @Override public double score(StockFactors factors) { return 50.0; }
        @Override public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                              List<Position> holdings, double availableCash,
                                              List<StockScore> todayRanked) {
            return List.of();
        }
    }

    private static final class StubProvider implements StrategyProvider {
        private final String id;
        private final int refresh;
        private final int lag;
        StubProvider(String id, int refresh, int lag) {
            this.id = id;
            this.refresh = refresh;
            this.lag = lag;
        }
        @Override public String id() { return id; }
        @Override public String name() { return id; }
        @Override public String benchmarkCode() { return "SH000905"; }
        @Override public TradingStrategy createStrategy() {
            return new StubStrategy(id, refresh, lag);
        }
        @Override public double singleMaxPct() { return 20; }
        @Override public double cashBufferPct() { return 15; }
        @Override public boolean contrarian() { return false; }
        @Override public BacktestPortfolio.PyramidParams pyramid() {
            return BacktestPortfolio.PyramidParams.DEFAULT;
        }
        @Override public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
            return null; // 本测试仅验证 phase1 面板任务统计
        }
    }

    private MultiBacktestService service(StrategyPluginRegistry registry,
                                        BatchFactorPipeline pipeline) {
        var runService = new BacktestRunService(null, null, null, null, null, null,
            null, null, 20);
        return new MultiBacktestService(runService,
            new BacktestResultWriter(dir.resolve("data")), registry, pipeline);
    }

    private static void execute(MultiBacktestService service,
                                MultiBacktestService.Job job) throws Exception {
        Method execute = MultiBacktestService.class.getDeclaredMethod("execute",
            MultiBacktestService.Job.class, Map.class);
        execute.setAccessible(true);
        var params = new LinkedHashMap<String, Object>();
        params.put("start", job.start);
        params.put("end", job.end);
        params.put("capital", job.capital);
        execute.invoke(service, job, params);
    }

    private void seedPanelData(LocalDate end) {
        String code = "600001";
        var dates = tradingDaysEnding(end, 130);
        var bars = new ArrayList<KLineBar>();
        var factors = new ArrayList<AdjustmentFactorStore.Factor>();
        for (int i = 0; i < dates.size(); i++) {
            double c = 10.0 * Math.pow(1.002, i);
            BigDecimal p = BigDecimal.valueOf(c).setScale(4, RoundingMode.HALF_UP);
            bars.add(new KLineStore.Bar(dates.get(i), p, p, p, p, 20_000_000L,
                p.multiply(BigDecimal.valueOf(20_000_000L)), KLineStore.ADJUST_NONE));
            factors.add(new AdjustmentFactorStore.Factor(dates.get(i), BigDecimal.ONE));
        }
        kline.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        factorStore.upsertFactors(code, Market.CN, factors);
        fin.upsert(code, List.of(new FundamentalsClient.FinIndicator(
            "2024-12-31", "2025-02-01", "年报",
            1000.0, 10.0, 200.0, 10.0, 40.0, 20.0, 15.0, 10.0,
            2.0, 5.0, 30.0, 2.0, 2.0, 1_000_000_000.0, 500_000_000.0)));
        try {
            Files.writeString(DataLayout.cacheDir().resolve("stocks.jsonl"),
                "{\"code\":\"" + code + "\",\"name\":\"甲\",\"market\":\"CN\","
                    + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n",
                StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void panelDisabledReportsZeroPanelTasksAndDistinctScoringDates() throws Exception {
        LocalDate start = LocalDate.of(2025, 3, 3);
        var days = tradingDaysStarting(start, 10);
        LocalDate end = days.get(days.size() - 1);
        var pipeline = new BatchFactorPipeline(kline, fin, factorEngine, index, sector,
            null, null);
        var registry = new StrategyPluginRegistry(() -> List.of(
            new StubProvider("lag90", 1, 90),
            new StubProvider("lag60", 1, 60)));
        var service = service(registry, pipeline);
        var job = new MultiBacktestService.Job("mb-disabled",
            List.of("lag90", "lag60"), start.toString(), end.toString(),
            1_000_000, "2025-01-01T00:00:00Z", null);
        execute(service, job);

        var union90 = MultiBacktestService.unionScoringDates(days, Map.of("lag90", 1));
        var union60 = MultiBacktestService.unionScoringDates(days, Map.of("lag60", 1));
        var distinct = new TreeSet<LocalDate>();
        distinct.addAll(union90);
        distinct.addAll(union60);
        assertFalse(job.panelEnabled, "panelEnabled 应 false");
        assertEquals(distinct.size(), job.scoringDates, "scoringDates 应为 distinct union");
        assertEquals(days.size(), job.scoringDates);
        assertEquals(0, job.panelTasks, "panelEnabled=false 时 panelTasks 必须为 0");
        assertEquals(0, job.panelDone, "panelEnabled=false 时无预热任务 panelDone=0");
        var json = job.toJson();
        assertEquals(0, ((Number) json.get("panelTasks")).intValue());
        assertEquals(distinct.size(), ((Number) json.get("scoringDates")).intValue());
    }

    @Test
    void panelEnabledReportsDistinctScoringDatesTaskSumAndProgressWithinTasks() throws Exception {
        System.setProperty("factor.panel.enabled", "true");
        LocalDate start = LocalDate.of(2025, 3, 3);
        var days = tradingDaysStarting(start, 10);
        LocalDate end = days.get(days.size() - 1);
        seedPanelData(end);
        var pipeline = new BatchFactorPipeline(kline, fin, factorEngine, index, sector,
            null, null);
        var registry = new StrategyPluginRegistry(() -> List.of(
            new StubProvider("lag90", 1, 90),
            new StubProvider("lag60", 5, 60)));
        var service = service(registry, pipeline);
        var job = new MultiBacktestService.Job("mb-enabled",
            List.of("lag90", "lag60"), start.toString(), end.toString(),
            1_000_000, "2025-01-01T00:00:00Z", null);
        execute(service, job);

        var union90 = MultiBacktestService.unionScoringDates(days, Map.of("lag90", 1));
        var union60 = MultiBacktestService.unionScoringDates(days, Map.of("lag60", 5));
        var distinct = new TreeSet<LocalDate>();
        distinct.addAll(union90);
        distinct.addAll(union60);
        int expectedTasks = union90.size() + union60.size();
        assertTrue(union90.size() > union60.size());
        assertTrue(job.panelEnabled);
        assertEquals(distinct.size(), job.scoringDates,
            "scoringDates 应为跨 lag 的 distinct union 日期数");
        assertEquals(expectedTasks, job.panelTasks,
            "panelTasks 应为各 lag 组 union 任务之和");
        assertTrue(job.panelDone <= job.panelTasks,
            "panelDone 不得超 panelTasks: " + job.panelDone + "/" + job.panelTasks);
        assertEquals(expectedTasks, job.panelDone,
            "全为历史日期时 panelDone 应等于总任务数");
        var json = job.toJson();
        assertEquals(distinct.size(), ((Number) json.get("scoringDates")).intValue());
        assertEquals(expectedTasks, ((Number) json.get("panelTasks")).intValue());
        assertEquals(job.panelDone, ((Number) json.get("panelDone")).intValue());
    }
}
