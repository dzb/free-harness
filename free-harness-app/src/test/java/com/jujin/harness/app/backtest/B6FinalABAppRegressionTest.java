package com.jujin.harness.app.backtest;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.engine.BacktestResult;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.backtest.report.BacktestResultWriter;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.service.UniverseCoverage;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.UniverseHistoryStore;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorCache;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.momentum.MomentumPlugin;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** B6 最终 A5 独立回归（app 侧）：标定 coverage 附加、多策略 lag 分组面板预热。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6FinalABAppRegressionTest {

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
    private UniverseHistoryStore universe;
    private StockInfoIndex index;
    private FactorEngine factorEngine;
    private SectorHeatService sector;
    private KLineMarketDataAccess marketData;
    private IndexKLineStore indexStore;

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
            "jdbc:sqlite:" + dir.resolve("ab-app.db") + "?busy_timeout=10000", "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        kline = new KLineStore(db, factorStore);
        fin = new FundamentalsStore(db);
        universe = new UniverseHistoryStore(db);
        index = new StockInfoIndex(null, universe);
        sector = new SectorHeatService();
        var news = new NewsCache(dir.resolve("cache"));
        var flow = new FundFlowCache(dir.resolve("cache"));
        factorEngine = new FactorEngine(kline, fin, flow, news, sector, null, null);
        indexStore = new IndexKLineStore(db);
        marketData = new KLineMarketDataAccess(kline, indexStore, index, sector);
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

    private static List<LocalDate> tradingDaysEnding(LocalDate asOf, int n) {
        var out = new ArrayList<LocalDate>();
        var d = asOf;
        while (out.size() < n) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(0, d);
            d = d.minusDays(1);
        }
        return out;
    }

    private static LocalDate tradingDayOnOrAfter(LocalDate d) {
        while (!TradingCalendar.isTradingDay(d, Market.CN)) d = d.plusDays(1);
        return d;
    }

    private void seedRawStock(String code, List<LocalDate> dates, double start, double growth) {
        var bars = new ArrayList<KLineBar>();
        var factors = new ArrayList<AdjustmentFactorStore.Factor>();
        for (int i = 0; i < dates.size(); i++) {
            double c = start * Math.pow(growth, i);
            BigDecimal p = BigDecimal.valueOf(c).setScale(4, RoundingMode.HALF_UP);
            bars.add(new KLineStore.Bar(dates.get(i), p, p, p, p, 20_000_000L,
                p.multiply(BigDecimal.valueOf(20_000_000L)), KLineStore.ADJUST_NONE));
            factors.add(new AdjustmentFactorStore.Factor(dates.get(i), BigDecimal.ONE));
        }
        kline.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        factorStore.upsertFactors(code, Market.CN, factors);
    }

    private void seedFund(String code) {
        fin.upsert(code, List.of(new FundamentalsClient.FinIndicator(
            "2024-12-31", "2025-02-01", "年报",
            1000.0, 10.0, 200.0, 10.0, 40.0, 20.0, 15.0, 10.0,
            2.0, 5.0, 30.0, 2.0, 2.0, 1_000_000_000.0, 500_000_000.0)));
    }

    private void writeStocks(String code, String name) throws Exception {
        Files.writeString(DataLayout.cacheDir().resolve("stocks.jsonl"),
            "{\"code\":\"" + code + "\",\"name\":\"" + name + "\",\"market\":\"CN\","
                + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n",
            StandardCharsets.UTF_8);
    }

    private ParameterCalibrationService calibrationService(StrategyPluginRegistry registry,
                                                            UniverseHistoryStore uh) {
        return new ParameterCalibrationService(new BacktestEngine(), marketData,
            new BacktestResultWriter(dir.resolve("data")), null, registry,
            dir.resolve("data"), uh);
    }

    // ── A5: ParameterCalibrationService runOnce 带 universeCoverage ──

    @Test
    void calibrationRunOnceAttachesUniverseCoverageAndOldCtorStaysCompatible() throws Exception {
        LocalDate day = tradingDayOnOrAfter(LocalDate.of(2025, 3, 3));
        writeStocks("600001", "甲");
        // 基准数据：覆盖 day-30..day+2，确保 engine benchmarkDataComplete。
        var bench = new ArrayList<IndexKLineStore.Bar>();
        for (LocalDate d = day.minusDays(30); !d.isAfter(day.plusDays(2)); d = d.plusDays(1)) {
            BigDecimal p = new BigDecimal("100.0000");
            bench.add(new IndexKLineStore.Bar(d, p, p, p, p, 1_000_000L));
        }
        indexStore.upsert("SH000905", bench);
        universe.snapshot(day, new LinkedHashMap<>(Map.of("600001", "甲")));

        var plugin = new MomentumPlugin(index, factorEngine, kline, fin, sector, null, null);
        var registry = new StrategyPluginRegistry(() -> List.of(plugin));
        Method runOnce = ParameterCalibrationService.class.getDeclaredMethod("runOnce",
            String.class, String.class, String.class, double.class, double.class);
        runOnce.setAccessible(true);

        var svc = calibrationService(registry, universe);
        BacktestResult result = invokeRunOnce(runOnce, svc, "momentum", day);
        assertNotNull(result, "runOnce 应返回结果");
        var expected = universe.coverage(day, day);
        assertEquals(expected.status(), result.universeCoverage().status(),
            "runOnce 结果应附加 universeHistory.coverage");
        assertNotEquals(UniverseCoverage.Status.UNKNOWN, result.universeCoverage().status());
        assertEquals(expected.firstSnapshot(), result.universeCoverage().firstSnapshot());
        assertEquals(expected.lastSnapshot(), result.universeCoverage().lastSnapshot());
        assertEquals(day, result.universeCoverage().firstSnapshot());

        // 旧 6 参构造兼容：仍可构造与运行；无 universeHistory 时保持 UNKNOWN。
        var oldSvc = new ParameterCalibrationService(new BacktestEngine(), marketData,
            new BacktestResultWriter(dir.resolve("data")), null, registry,
            dir.resolve("data"));
        BacktestResult oldResult = invokeRunOnce(runOnce, oldSvc, "momentum", day);
        assertNotNull(oldResult);
        assertEquals(UniverseCoverage.Status.UNKNOWN, oldResult.universeCoverage().status());
    }

    private static BacktestResult invokeRunOnce(Method m, ParameterCalibrationService svc,
                                                String strategy, LocalDate day) throws Exception {
        try {
            return (BacktestResult) m.invoke(svc, strategy, day.toString(), day.toString(),
                1_000_000.0, 0.20);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Exception ex) throw ex;
            throw new RuntimeException(e.getCause());
        }
    }

    // ── A5: MultiBacktestService 按 publishLagDays 分组预热 ─────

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
        boolean createScoringProviderCalled;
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
            createScoringProviderCalled = true;
            return null;
        }
    }

    @Test
    void multiBacktestWarmsPanelsPerPublishLagGroup() throws Exception {
        System.setProperty("factor.panel.enabled", "true");
        LocalDate start = tradingDayOnOrAfter(LocalDate.of(2025, 3, 3));
        LocalDate end = start.plusDays(13);
        var days = MultiBacktestService.tradingDays(start, end);
        assertTrue(days.size() >= 5, "区间应包含足够交易日: " + days);
        String code = "600001";
        var dates = tradingDaysEnding(end, 130);
        seedRawStock(code, dates, 10.0, 1.002);
        seedFund(code);
        writeStocks(code, "甲");

        var pipeline = new BatchFactorPipeline(kline, fin, factorEngine, index, sector,
            null, null);
        var p90 = new StubProvider("stub90", 1, 90);
        var p60 = new StubProvider("stub60", 5, 60);
        var registry = new StrategyPluginRegistry(() -> List.of(p90, p60));
        var runService = new BacktestRunService(null, null, null, null, null, null,
            null, null, 20);
        var service = new MultiBacktestService(runService,
            new BacktestResultWriter(dir.resolve("data")), registry, pipeline);

        var job = new MultiBacktestService.Job("mb-ab", List.of("stub90", "stub60"),
            start.toString(), end.toString(), 1_000_000, "2025-01-01T00:00:00Z", null);
        var params = new LinkedHashMap<String, Object>();
        params.put("start", start.toString());
        params.put("end", end.toString());
        params.put("capital", 1_000_000.0);
        Method execute = MultiBacktestService.class.getDeclaredMethod("execute",
            MultiBacktestService.Job.class, Map.class);
        execute.setAccessible(true);
        execute.invoke(service, job, params);

        var union90 = MultiBacktestService.unionScoringDates(days, Map.of("stub90", 1));
        var union60 = MultiBacktestService.unionScoringDates(days, Map.of("stub60", 5));
        int expectedTotal = union90.size() + union60.size();
        var distinct = new java.util.TreeSet<LocalDate>();
        distinct.addAll(union90);
        distinct.addAll(union60);
        assertNotEquals(union90.size(), union60.size(), "两 lag 组日期集合应不同");
        assertTrue(job.panelEnabled, "panel 应启用");
        assertEquals(distinct.size(), job.scoringDates,
            "scoringDates 应为 distinct union 日期数");
        assertEquals(expectedTotal, job.panelTasks,
            "panelTasks 应为跨 lag 组总预热任务数");
        assertEquals(expectedTotal, job.panelDone,
            "panelDone 进度应覆盖每个 lag 组的全部评分日期");

        // 每 lag 组面板文件按各自日期集合落盘（lag60 不得预热 lag90 的全量日期）。
        Map<String, Set<String>> filesByLag = new LinkedHashMap<>();
        Path root = DataLayout.outputsDir().resolve("factor-panel");
        assertTrue(Files.isDirectory(root), "应生成 factor-panel 输出目录: " + root);
        try (var walk = Files.walk(root)) {
            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                String name = f.getFileName().toString();
                if (!name.endsWith(".jsonl.gz")) continue;
                String lagDir = null;
                for (Path part : f) {
                    String s = part.toString();
                    if (s.equals("lag90") || s.equals("lag60")) lagDir = s;
                }
                if (lagDir == null) continue;
                filesByLag.computeIfAbsent(lagDir, k -> new LinkedHashSet<>())
                    .add(name.substring(0, name.length() - ".jsonl.gz".length()));
            }
        }
        Set<String> expected90 = new LinkedHashSet<>();
        for (LocalDate d : union90) expected90.add(d.toString());
        Set<String> expected60 = new LinkedHashSet<>();
        for (LocalDate d : union60) expected60.add(d.toString());
        assertEquals(expected90, filesByLag.get("lag90"),
            "lag90 组应只为 union90 日期构建面板: " + filesByLag);
        assertEquals(expected60, filesByLag.get("lag60"),
            "lag60 组应只为 union60 日期构建面板: " + filesByLag);
        assertTrue(filesByLag.get("lag60").size() < filesByLag.get("lag90").size());
    }
}
