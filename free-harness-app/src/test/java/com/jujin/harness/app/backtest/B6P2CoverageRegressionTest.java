package com.jujin.harness.app.backtest;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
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
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.service.UniverseSnapshotService;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** B6 剩余 P2 Coverage 独立回归：Calibration Cell coverage、MultiBacktest coverage 与任务计数。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6P2CoverageRegressionTest {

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
    private SectorHeatService sector;
    private FactorEngine factorEngine;
    private IndexKLineStore indexStore;
    private KLineMarketDataAccess marketData;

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
            "jdbc:sqlite:" + dir.resolve("p2-coverage.db") + "?busy_timeout=10000", "sa", ""));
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

    private static LocalDate tradingDayOnOrAfter(LocalDate d) {
        while (!TradingCalendar.isTradingDay(d, Market.CN)) d = d.plusDays(1);
        return d;
    }

    private void writeStocks(String code, String name) throws Exception {
        Files.writeString(DataLayout.cacheDir().resolve("stocks.jsonl"),
            "{\"code\":\"" + code + "\",\"name\":\"" + name + "\",\"market\":\"CN\","
                + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n",
            StandardCharsets.UTF_8);
    }

    private void seedBenchmark(LocalDate center) {
        var bench = new ArrayList<KLineBar>();
        for (LocalDate d = center.minusDays(30); !d.isAfter(center.plusDays(2));
             d = d.plusDays(1)) {
            BigDecimal p = new BigDecimal("100.0000");
            bench.add(new IndexKLineStore.Bar(d, p, p, p, p, 1_000_000L));
        }
        indexStore.upsert("SH000905", bench);
    }

    // ── CalibrationReport.Cell universeCoverage ────────────────

    @Test
    void calibrationCellSerializesUniverseCoverageAndRealCalibrateFillsIt() throws Exception {
        var cov = Map.<String, Object>of("status", "COVERED",
            "firstSnapshot", "2025-03-03", "lastSnapshot", "2025-03-03", "note", "ok");
        var cell = new ParameterCalibrationService.Cell(
            Map.of("value.entryValueMin", "45"), Map.of("totalReturn", 0.1), null,
            "ok", Map.of("completed", true), cov);
        var json = cell.toJson();
        assertEquals(cov, json.get("universeCoverage"), "Cell.toJson 应写入 universeCoverage");
        assertEquals("ok", json.get("status"));

        // 旧构造兼容：3 参 / 5 参 Cell universeCoverage=null，toJson 不写该键。
        var legacy3 = new ParameterCalibrationService.Cell(Map.of(), Map.of(), null);
        assertNull(legacy3.universeCoverage());
        assertFalse(legacy3.toJson().containsKey("universeCoverage"));
        var legacy5 = new ParameterCalibrationService.Cell(Map.of(), Map.of(), null,
            "ok", null);
        assertNull(legacy5.universeCoverage());
        assertFalse(legacy5.toJson().containsKey("universeCoverage"));

        // 真实 calibrate：单格 runOnce 结果 coverage 写入 Cell 与 JSON。
        LocalDate day = tradingDayOnOrAfter(LocalDate.of(2025, 3, 3));
        writeStocks("600001", "甲");
        seedBenchmark(day);
        universe.snapshot(day, new LinkedHashMap<>(Map.of("600001", "甲")));
        var plugin = new MomentumPlugin(index, factorEngine, kline, fin, sector, null, null);
        var registry = new StrategyPluginRegistry(() -> List.of(plugin));
        Path dataRoot = dir.resolve("data");
        var svc = new ParameterCalibrationService(new BacktestEngine(), marketData,
            new BacktestResultWriter(dataRoot), null, registry, dataRoot, universe);
        var report = svc.calibrate("momentum", day.toString(), day.toString(), 1_000_000,
            Map.of("value.entryValueMin", List.of("45")), 0.20);
        assertEquals(1, report.rows().size());
        var cellReal = report.rows().get(0);
        assertNotNull(cellReal.universeCoverage(), "真实标定 Cell 应写入 universeCoverage");
        assertEquals("COVERED", cellReal.universeCoverage().get("status"));
        var realJson = cellReal.toJson();
        assertTrue(realJson.get("universeCoverage") instanceof Map<?, ?>,
            "C=CalibrationReport.Cell.toJson 应含 universeCoverage: " + realJson);
        assertEquals("COVERED", ((Map<?, ?>) realJson.get("universeCoverage")).get("status"));
        var reportJson = report.toJson();
        var rowsJson = (List<?>) reportJson.get("rows");
        assertNotNull(rowsJson);
        assertTrue(((Map<?, ?>) rowsJson.get(0)).containsKey("universeCoverage"));
    }

    // ── MultiBacktest coverage + scoringDates/panelTasks/panelDone ──

    private static final class FailingStrategy implements TradingStrategy {
        @Override public String strategyId() { return "fail60"; }
        @Override public int scoreRefreshInterval() { return 1; }
        @Override public int publishLagDays() { return 60; }
        @Override public double score(StockFactors factors) { return 50.0; }
        @Override public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                              List<Position> holdings, double availableCash,
                                              List<StockScore> todayRanked) {
            return List.of();
        }
    }

    private static final class FailingProvider implements StrategyProvider {
        @Override public String id() { return "fail60"; }
        @Override public String name() { return "fail60"; }
        @Override public String benchmarkCode() { return "SH000905"; }
        @Override public TradingStrategy createStrategy() { return new FailingStrategy(); }
        @Override public double singleMaxPct() { return 20; }
        @Override public double cashBufferPct() { return 15; }
        @Override public boolean contrarian() { return false; }
        @Override public BacktestPortfolio.PyramidParams pyramid() {
            return BacktestPortfolio.PyramidParams.DEFAULT;
        }
        @Override public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
            return null; // 触发 MultiBacktest phase2 失败路径
        }
    }

    @Test
    void multiBacktestFillsCoverageOnSuccessNullOnFailureAndDistinctTaskCounts() throws Exception {
        LocalDate day = tradingDayOnOrAfter(LocalDate.of(2026, 3, 2));
        String code = "600001";
        writeStocks(code, "甲");
        seedBenchmark(day);
        // 复权因子覆盖起点满足 start-460 校验。
        factorStore.upsertFactors(code, Market.CN, List.of(
            new AdjustmentFactorStore.Factor(LocalDate.of(2023, 1, 1), BigDecimal.ONE)));
        universe.snapshot(day, new LinkedHashMap<>(Map.of(code, "甲")));
        var plugin = new MomentumPlugin(index, factorEngine, kline, fin, sector, null, null);
        var fail = new FailingProvider();
        var registry = new StrategyPluginRegistry(() -> List.of(plugin, fail));
        Path dataRoot = dir.resolve("data");
        var writer = new BacktestResultWriter(dataRoot);
        var engine = new BacktestEngine();
        var pipeline = new BatchFactorPipeline(kline, fin, factorEngine, index, sector,
            null, null);
        var runService = new BacktestRunService(engine, marketData, writer, null, registry,
            null, new UniverseSnapshotService(index, universe), fin, 20);
        var service = new MultiBacktestService(runService, writer, registry, pipeline);

        var job = new MultiBacktestService.Job("mb-p2", List.of("momentum", "fail60"),
            day.toString(), day.toString(), 1_000_000, "2025-01-01T00:00:00Z", null);
        var params = new LinkedHashMap<String, Object>();
        params.put("start", day.toString());
        params.put("end", day.toString());
        params.put("capital", 1_000_000.0);
        Method execute = MultiBacktestService.class.getDeclaredMethod("execute",
            MultiBacktestService.Job.class, Map.class);
        execute.setAccessible(true);
        execute.invoke(service, job, params);

        // 单日区间两策略：每 lag 组 1 个任务，跨 lag 总任务 2，distinct union=1；panel 关闭 panelDone=0。
        var days = MultiBacktestService.tradingDays(day, day);
        assertEquals(1, days.size());
        var momStrategy = plugin.createStrategy();
        int expectedTasks = MultiBacktestService.unionScoringDates(days,
            Map.of("momentum", Math.max(1, momStrategy.scoreRefreshInterval()),
                "fail60", 1)).size()
            + MultiBacktestService.unionScoringDates(days, Map.of("fail60", 1)).size();
        assertEquals(2, expectedTasks);
        assertEquals(1, job.scoringDates, "scoringDates 应为跨 lag distinct union 日期数");
        int expectedPanelTasks = job.panelEnabled ? expectedTasks : 0;
        assertEquals(expectedPanelTasks, job.panelTasks,
            "panelEnabled=false 时 panelTasks=0，否则为跨 lag 总预热任务数");
        assertTrue(job.panelDone <= job.panelTasks,
            "panelDone 不得超 panelTasks: " + job.panelDone + "/" + job.panelTasks);
        var jobJson = job.toJson();
        assertEquals(1, ((Number) jobJson.get("scoringDates")).intValue());
        assertEquals(expectedPanelTasks, ((Number) jobJson.get("panelTasks")).intValue());
        assertEquals(job.panelDone, ((Number) jobJson.get("panelDone")).intValue());

        Map<String, MultiBacktestService.StrategyResult> byStrategy = new LinkedHashMap<>();
        for (var r : job.results) byStrategy.put(r.strategy(), r);
        assertEquals(2, byStrategy.size(), "应有成功+失败两条 StrategyResult: " + job.results);
        var ok = byStrategy.get("momentum");
        assertEquals("completed", ok.status(), "momentum 应成功: " + ok);
        assertNotNull(ok.universeCoverage(), "成功结果应填充 universeCoverage");
        assertEquals("COVERED", ok.universeCoverage().get("status"));
        assertNotNull(ok.toJson().get("universeCoverage"));

        var failed = byStrategy.get("fail60");
        assertEquals("failed", failed.status());
        assertNull(failed.universeCoverage(), "失败结果 universeCoverage 必须为 null");
        var failedJson = failed.toJson();
        assertTrue(failedJson.containsKey("universeCoverage"));
        assertNull(failedJson.get("universeCoverage"));
    }
}
