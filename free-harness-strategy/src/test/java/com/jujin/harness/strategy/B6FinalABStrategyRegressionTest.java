package com.jujin.harness.strategy;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.engine.KLineCacheManager;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.DefaultCustomFactorScorer;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.IndustryHistoryStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.UniverseHistoryStore;
import com.jujin.harness.market.store.db.BatchReadPool;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.aigu.AiguEngine;
import com.jujin.harness.strategy.aigu.AiguPolicy;
import com.jujin.harness.strategy.aigu.AiguTradeParams;
import com.jujin.harness.strategy.policy.TradingStrategy;
import com.jujin.harness.strategy.value.ValueParams;
import com.jujin.harness.strategy.value.ValueStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** B6 最终 A/B 独立回归（strategy 侧）：A1 调用点、A2 零量、A3 分类/行业、B1-B3。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6FinalABStrategyRegressionTest {

    private static final List<String> KEYS = List.of(
        "harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir", "factor.panel.enabled",
        "value.model", "value.brickGap");

    @TempDir
    Path dir;

    private final Map<String, String> oldProps = new LinkedHashMap<>();
    private Database db;
    private KLineStore kline;
    private AdjustmentFactorStore factorStore;
    private FundamentalsStore fin;
    private UniverseHistoryStore universe;
    private IndustryHistoryStore industry;
    private NewsCache news;
    private FundFlowCache flow;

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
            "jdbc:sqlite:" + dir.resolve("ab-strategy.db") + "?busy_timeout=10000", "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        kline = new KLineStore(db, factorStore);
        fin = new FundamentalsStore(db);
        universe = new UniverseHistoryStore(db);
        industry = new IndustryHistoryStore(db);
        Path injected = dir.resolve("injected-cache");
        news = new NewsCache(injected);
        flow = new FundFlowCache(injected);
    }

    @AfterEach
    void tearDown() {
        FactorCache.GLOBAL.clear();
        KLineCacheManager.clear();
        if (db != null) db.close();
        for (var e : oldProps.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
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

    private static MarketSnapshot snapshot(LocalDate date, Map<String, Double> prices,
                                            int phase) {
        return new MarketSnapshot(date, Market.CN, prices, Map.of(), Map.of(),
            0, 0, 80, 0, 2, null, c -> List.of(), phase);
    }

    private static MarketSnapshot snapshot(LocalDate date, Map<String, Double> prices) {
        return snapshot(date, prices, MarketSnapshot.PHASE_FULL);
    }

    private void seedRawStock(String code, List<LocalDate> dates, double start, double growth,
                              double factor) {
        var bars = new ArrayList<KLineBar>();
        var factors = new ArrayList<AdjustmentFactorStore.Factor>();
        for (int i = 0; i < dates.size(); i++) {
            double c = start * Math.pow(growth, i);
            BigDecimal p = BigDecimal.valueOf(c).setScale(4, RoundingMode.HALF_UP);
            bars.add(new KLineStore.Bar(dates.get(i), p, p, p, p, 20_000_000L,
                p.multiply(BigDecimal.valueOf(20_000_000L)), KLineStore.ADJUST_NONE));
            factors.add(new AdjustmentFactorStore.Factor(dates.get(i),
                BigDecimal.valueOf(factor)));
        }
        kline.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        factorStore.upsertFactors(code, Market.CN, factors);
    }

    private void seedStoredBars(String code, List<LocalDate> dates, String adjust,
                                KLineStore.Period period) {
        var bars = new ArrayList<KLineBar>();
        for (LocalDate d : dates) {
            BigDecimal p = new BigDecimal("10.0000");
            bars.add(new KLineStore.Bar(d, p, p, p, p, 20_000_000L,
                new BigDecimal("200000000"), adjust));
        }
        kline.upsert(bars, code, Market.CN, period, adjust);
    }

    private void seedFund(String code, double eps, double bps, double revenue, double profit) {
        fin.upsert(code, List.of(new FundamentalsClient.FinIndicator(
            "2024-12-31", "2025-02-01", "年报",
            revenue, 10.0, profit, 10.0, 40.0, 20.0, 15.0, 10.0,
            eps, bps, 30.0, 2.0, 2.0, 1_000_000_000.0, 500_000_000.0)));
    }

    private void writeStocks(String... codeNamePairs) throws Exception {
        Files.createDirectories(DataLayout.cacheDir());
        var sb = new StringBuilder();
        for (int i = 0; i + 1 < codeNamePairs.length; i += 2) {
            sb.append("{\"code\":\"").append(codeNamePairs[i]).append("\",\"name\":\"")
                .append(codeNamePairs[i + 1]).append("\",\"market\":\"CN\",\"exchange\":\"SSE\",")
                .append("\"board\":\"MAIN\",\"area\":\"\"}\n");
        }
        Files.writeString(DataLayout.cacheDir().resolve("stocks.jsonl"), sb.toString());
    }

    private FactorEngine engine(SectorHeatService sector) {
        return new FactorEngine(kline, fin, flow, news, sector, null, null);
    }

    private static final class CaptureStrategy implements TradingStrategy {
        private final String sid;
        private final int refresh;
        private final boolean weekly;
        List<StockScore> ranked = List.of();
        CaptureStrategy(String sid) { this(sid, 1, false); }
        CaptureStrategy(String sid, int refresh, boolean weekly) {
            this.sid = sid;
            this.refresh = refresh;
            this.weekly = weekly;
        }
        @Override public String strategyId() { return sid; }
        @Override public int scoreRefreshInterval() { return refresh; }
        @Override public boolean weeklyTrendConfirm() { return weekly; }
        @Override public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                              List<Position> holdings, double availableCash,
                                              List<StockScore> todayRanked) {
            ranked = List.copyOf(todayRanked);
            return List.of();
        }
        @Override public double score(StockFactors factors) {
            return factors.score(ScoringProfile.fromId(sid).weights());
        }
    }

    // ── A1: ScoringSignalProvider 逆击 / 周K / 持仓刷新 ────────

    @Test
    void scoringProviderStoredAdjustThrowsInCounterStrikeWeeklyAndHeldRefresh() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 5, 6);
        for (String adjust : List.of(KLineStore.ADJUST_QFQ, KLineStore.ADJUST_HFQ)) {
            String code = "600011";
            seedStoredBars(code, List.of(asOf), adjust, KLineStore.Period.DAILY);
            seedStoredBars(code, List.of(asOf), adjust, KLineStore.Period.WEEKLY);
            writeStocks(code, "甲");

            // 1) 逆击回补：减半观察仓 → detectCounterStrikeBuyBacks → query(DAILY, QFQ, asOf)
            var strikeStrat = new CaptureStrategy("momentum");
            var strikeProvider = new ScoringSignalProvider(strikeStrat, new StockInfoIndex(null),
                null, kline, null, null)
                .withCounterStrikeBuyBack(true)
                .withWeeklyTrendConfirm(false)
                .withHeldDailyScoring(false);
            setField(strikeProvider, "scoreCacheDate", asOf);
            setField(strikeProvider, "scoreCache", List.of());
            var reduced = new Position(code, "甲", "momentum", 100, 10.0,
                asOf.minusDays(10), asOf.minusDays(1), 10.0);
            reduced.recordReduced(50);
            assertThrows(KLineStore.AdjustmentMismatchException.class,
                () -> strikeProvider.evaluate(asOf, snapshot(asOf, Map.of(code, 10.0)),
                    List.of(reduced), 100_000),
                "存量 " + adjust + " bars 逆击路径必须抛 PIT 错误而不是静默跳过");

            // 2) 周K趋势破位：盈利持仓 → detectWeeklyTrendBreak → query(WEEKLY, QFQ, asOf)
            var weeklyStrat = new CaptureStrategy("momentum", 1, true);
            var weeklyProvider = new ScoringSignalProvider(weeklyStrat, new StockInfoIndex(null),
                null, kline, null, null)
                .withCounterStrikeBuyBack(false)
                .withWeeklyTrendConfirm(true)
                .withHeldDailyScoring(false);
            setField(weeklyProvider, "scoreCacheDate", asOf);
            setField(weeklyProvider, "scoreCache", List.of());
            var profitPos = new Position(code, "甲", "momentum", 100, 10.0,
                asOf.minusDays(10), asOf.minusDays(1), 12.0, 100, 10.0, 15.0);
            assertThrows(KLineStore.AdjustmentMismatchException.class,
                () -> weeklyProvider.evaluate(asOf, snapshot(asOf, Map.of(code, 12.0)),
                    List.of(profitPos), 100_000),
                "存量 " + adjust + " bars 周K路径必须抛 PIT 错误");

            // 3) 持仓每日刷新：refreshHeldScores → factorEngine.compute → query(DAILY, QFQ, asOf)
            var heldProvider = new ScoringSignalProvider(new CaptureStrategy("momentum"),
                new StockInfoIndex(null), engine(new SectorHeatService()), kline, fin,
                new SectorHeatService())
                .withCounterStrikeBuyBack(false)
                .withWeeklyTrendConfirm(false);
            setField(heldProvider, "scoreCacheDate", asOf);
            setField(heldProvider, "scoreCache", List.of());
            var heldPos = new Position(code, "甲", "momentum", 100, 10.0,
                asOf.minusDays(10), asOf.minusDays(1), 10.0);
            assertThrows(KLineStore.AdjustmentMismatchException.class,
                () -> heldProvider.evaluate(asOf, snapshot(asOf, Map.of(code, 10.0)),
                    List.of(heldPos), 100_000),
                "存量 " + adjust + " bars 持仓刷新路径必须抛 PIT 错误");
        }
    }

    // ── A1: ValueStrategy counterStrike ────────────────────────

    @Test
    void valueStrategyCounterStrikeStoredAdjustThrowsInsteadOfSwallow() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 6, 10);
        System.setProperty("value.model", "brick");
        System.setProperty("value.brickGap", "2");
        for (String adjust : List.of(KLineStore.ADJUST_QFQ, KLineStore.ADJUST_HFQ)) {
            String code = "600012";
            seedStoredBars(code, List.of(asOf), adjust, KLineStore.Period.DAILY);
            var val = new ValueStrategy(ValueParams.defaults(), null, kline);
            var pos = new Position(code, "甲", "value", 1_000, 10.0,
                asOf.minusDays(30), asOf.minusDays(1), 10.0);
            var ranked = List.of(new StockScore(code, "甲", "行业",
                50, 80, 50, 50, 80, 50, 50, 80, 50, 50, 50, Map.of()));
            var snap = snapshot(asOf, Map.of(code, 10.0), MarketSnapshot.PHASE_WAIT);
            // 第一天 brickGap 未到（不触发逆击查询）；第二天 gap 满足，达到 counterStrike 调用点。
            assertDoesNotThrow(() -> val.evaluate(asOf, snap, List.of(pos), 100_000, ranked));
            var ex = assertThrows(KLineStore.AdjustmentMismatchException.class,
                () -> val.evaluate(asOf.plusDays(1), snap, List.of(pos), 100_000, ranked),
                "存量 " + adjust + " bars ValueStrategy.counterStrike 必须抛 PIT 错误");
            assertNotNull(ex.getMessage());
        }
    }

    // ── A1: AiguEngine.barsThrough ─────────────────────────────

    @Test
    void aiguEngineStoredAdjustThrowsViaBarsThrough() {
        LocalDate asOf = LocalDate.of(2025, 6, 10);
        for (String adjust : List.of(KLineStore.ADJUST_QFQ, KLineStore.ADJUST_HFQ)) {
            String code = "600013";
            seedStoredBars(code, List.of(asOf), adjust, KLineStore.Period.DAILY);
            var engine = new AiguEngine(AiguPolicy.production(AiguTradeParams.defaults()),
                null, kline);
            var ranked = List.of(new StockScore(code, "甲", "",
                50, 50, 50, 50, 50, 50, 50, 50, 50, 50, 50, Map.of()));
            var snap = snapshot(asOf, Map.of(code, 10.0));
            assertThrows(KLineStore.AdjustmentMismatchException.class,
                () -> engine.evaluate(asOf, snap, List.of(), 1_000_000, ranked),
                "存量 " + adjust + " bars AiguEngine.barsThrough 必须抛 PIT 错误");
        }
    }

    // ── A1: KLineMarketDataAccess.barsThrough ──────────────────

    @Test
    void klineMarketDataAccessStoredAdjustThrowsViaBarsThrough() {
        LocalDate asOf = LocalDate.of(2025, 6, 10);
        for (String adjust : List.of(KLineStore.ADJUST_QFQ, KLineStore.ADJUST_HFQ)) {
            String code = "600014";
            seedStoredBars(code, List.of(asOf), adjust, KLineStore.Period.DAILY);
            KLineCacheManager.clear();
            var access = new KLineMarketDataAccess(kline, null, null, null);
            assertThrows(KLineStore.AdjustmentMismatchException.class,
                () -> access.isTrapDay(code, Market.CN, asOf),
                "存量 " + adjust + " bars barsThrough 必须抛 PIT 错误（不静默空列表）");
        }
    }

    // ── A1: BatchScoreEngine.scoreStock ────────────────────────

    @Test
    void batchScoreEngineScoreStockStoredAdjustThrowsViaBatchReadPool() throws Exception {
        LocalDate today = com.jujin.harness.market.TimeUtils.nowCn();
        Path marketDb = DataLayout.marketDb();
        Files.createDirectories(marketDb.getParent());
        String adjust = KLineStore.ADJUST_QFQ;
        String code = "600015";
        var db2 = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + marketDb + "?busy_timeout=10000", "sa", ""));
        try {
            var fs = new AdjustmentFactorStore(db2);
            var ks = new KLineStore(db2, fs);
            var bars = new ArrayList<KLineBar>();
            BigDecimal p = new BigDecimal("10.0000");
            bars.add(new KLineStore.Bar(today, p, p, p, p, 20_000_000L,
                new BigDecimal("200000000"), adjust));
            ks.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, adjust);
        } finally {
            db2.close();
        }
        var pool = new BatchReadPool();
        try {
            var engine = new BatchScoreEngine(null, null, pool, null);
            assertThrows(KLineStore.AdjustmentMismatchException.class,
                () -> engine.scoreStock(StockIdentity.of(code, "甲", Market.CN)),
                "BatchScoreEngine.scoreStock 必须走 PIT QFQ 查询并抛存量口径错误");
        } finally {
            pool.close();
        }
    }

    // ── A2: 零成交量 bar 不可交易 ──────────────────────────────

    @Test
    void zeroVolumeBarMarksSuspendedAndBrokerRejectsTrading() throws Exception {
        LocalDate d = LocalDate.of(2025, 7, 15);
        String zero = "600021";
        String normal = "600022";
        writeStocks(zero, "零量", normal, "正常");
        BigDecimal c = new BigDecimal("10.0000");
        kline.upsert(List.of(new KLineStore.Bar(d, c, c, c, c, 0L, BigDecimal.ZERO)),
            zero, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        kline.upsert(List.of(new KLineStore.Bar(d, c, c, c, c, 1_000L, new BigDecimal("10000"))),
            normal, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        KLineCacheManager.clear();
        var access = new KLineMarketDataAccess(kline, new IndexKLineStore(db),
            new StockInfoIndex(null), new SectorHeatService());
        try {
            assertFalse(access.hasBarOn(zero, Market.CN, d), "volume=0 当日 bar 视为不可交易");
            assertTrue(access.openPrice(zero, Market.CN, d).isEmpty(), "零量 bar 不提供开盘价");
            assertTrue(access.hasBarOn(normal, Market.CN, d), "volume>0 正常有 bar");
            assertTrue(access.openPrice(normal, Market.CN, d).isPresent());

            var snap = access.snapshot(d, Market.CN);
            assertTrue(snap.isSuspended(zero), "零量 bar 快照应标记 suspended");
            assertFalse(snap.isSuspended(normal), "正常量 bar 快照不应 suspended");
            var broker = DefaultBroker.standard();
            assertFalse(broker.isBuyable(zero, snap), "broker 不得买入零量/停牌股");
            assertTrue(broker.isBuyable(normal, snap), "正常量 bar 应可买入");
        } finally {
            KLineCacheManager.clear();
        }
    }

    // ── A3: SectorHeat 时区 / 重试 / 历史不回退当前 ─────────────

    @Test
    void sectorHeatParsesShanghaiBoundaryRetriesHistoryAndNeverFallsBackToCurrent()
            throws Exception {
        assertEquals(LocalDate.of(2025, 3, 3),
            SectorHeatService.parseEffectiveFrom("2025-03-02T16:30:00Z"));
        assertEquals(LocalDate.of(2025, 3, 3),
            SectorHeatService.parseEffectiveFrom("2025-03-02T16:00:00Z"));
        assertEquals(LocalDate.of(2025, 3, 2),
            SectorHeatService.parseEffectiveFrom("2025-03-02T15:59:59Z"));

        var service = new SectorHeatService();
        LocalDate d2 = LocalDate.of(2025, 3, 2);
        LocalDate d3 = LocalDate.of(2025, 3, 3);
        // history 首次缺失：不缓存负结果。
        assertTrue(service.getConceptTags("600031", d2).isEmpty());

        Path hist = DataLayout.cacheDir().resolve("stock_info_history.jsonl");
        Files.writeString(hist,
            "{\"code\":\"600031\",\"effectiveFrom\":\"2025-03-02T16:30:00Z\",\"conceptTags\":[\"边界\"]}\n"
                + "{\"code\":\"600032\",\"effectiveFrom\":\"2025-03-02T15:59:59Z\",\"conceptTags\":[\"前日\"]}\n"
                + "{\"code\":\"600033\",\"effectiveFrom\":\"2025-03-02T16:00:00Z\",\"conceptTags\":[\"零点\"]}\n"
                + "{\"code\":\"600034\",\"effectiveFrom\":\"2025-03-02\",\"conceptTags\":[\"日期\"]}\n",
            StandardCharsets.UTF_8);
        // 文件出现后同一实例可重试加载。
        assertEquals(List.of("边界"), service.getConceptTags("600031", d3),
            "16:30Z = 上海 2025-03-03 00:30，应归 3/3");
        assertTrue(service.getConceptTags("600031", d2).isEmpty(),
            "上海 3/3 才生效，3/2 不可见");
        assertEquals(List.of("前日"), service.getConceptTags("600032", d2),
            "15:59:59Z = 上海 3/2 23:59:59");
        assertTrue(service.getConceptTags("600033", d2).isEmpty(),
            "16:00Z = 上海 3/3 00:00，应归 3/3");
        assertEquals(List.of("零点"), service.getConceptTags("600033", d3));
        assertEquals(List.of("日期"), service.getConceptTags("600034", d2));

        // 当前 stock_info 有标签，但历史 asOf 无记录不得回退当前。
        Path info = DataLayout.cacheDir().resolve("stock_info.jsonl");
        Files.writeString(info,
            "{\"code\":\"600031\",\"conceptTags\":[\"当前板块\"]}\n"
                + "{\"code\":\"600035\",\"conceptTags\":[\"仅当前\"]}\n",
            StandardCharsets.UTF_8);
        service.resetRunCaches();
        assertEquals(List.of("当前板块"), service.getConceptTags("600031"));
        assertEquals(List.of("仅当前"), service.getConceptTags("600035"));
        assertTrue(service.getConceptTags("600035", d2).isEmpty(),
            "历史 asOf 无该股历史记录时不得回退当前 cache");
    }

    // ── A3: KLineMarketDataAccess tagResolver asOf ─────────────

    @Test
    void klineMarketDataAccessTagsResolveBySnapshotDate() throws Exception {
        LocalDate d1 = LocalDate.of(2025, 8, 4);
        LocalDate d2 = LocalDate.of(2025, 8, 6);
        String code = "600041";
        writeStocks(code, "甲");
        Files.writeString(DataLayout.cacheDir().resolve("stock_info_history.jsonl"),
            "{\"code\":\"600041\",\"effectiveFrom\":\"2025-08-01\",\"conceptTags\":[\"老板块\"]}\n"
                + "{\"code\":\"600041\",\"effectiveFrom\":\"2025-08-05\",\"conceptTags\":[\"新板块\"]}\n",
            StandardCharsets.UTF_8);
        Files.writeString(DataLayout.cacheDir().resolve("stock_info.jsonl"),
            "{\"code\":\"600041\",\"conceptTags\":[\"当前板块\"]}\n", StandardCharsets.UTF_8);
        var access = new KLineMarketDataAccess(kline, new IndexKLineStore(db),
            new StockInfoIndex(null), new SectorHeatService());
        var s1 = access.snapshot(d1, Market.CN);
        assertEquals(List.of("老板块"), s1.tagResolver().apply(code),
            "tagResolver 必须按 snapshot 日期解析历史标签");
        var s2 = access.snapshot(d2, Market.CN);
        assertEquals(List.of("新板块"), s2.tagResolver().apply(code));
    }

    // ── A3: BatchFactorPipeline 行业无 history 返回空 + serial/batch 一致 ──

    @Test
    void pipelineIndustryWithoutHistoryIsEmptyAndSerialMatchesBatchSnapshot() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 9, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600051";
        String b = "600052";
        seedRawStock(a, dates, 10.0, 1.003, 1.0);
        seedRawStock(b, dates, 12.0, 1.001, 1.0);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        seedFund(b, 1.5, 4.0, 800.0, 150.0);
        writeStocks(a, "甲", b, "乙");
        var idx = new StockInfoIndex(null);
        var sector = new SectorHeatService();
        var eng = engine(sector);
        var pipeline = new BatchFactorPipeline(kline, fin, eng, idx, sector, null, industry);

        // 无 industry history：即使 stock_info 有行业，也返回空串（无当前回退）。
        var noHist = pipeline.computeAsOf(asOf, ScoringProfile.MOMENTUM);
        var noHistMap = new LinkedHashMap<String, String>();
        for (var e : noHist) noHistMap.put(e.getKey().code(), e.getKey().industry());
        assertFalse(noHistMap.isEmpty(), "应产出评分: " + noHist);
        assertTrue(noHistMap.values().stream().allMatch(s -> s == null || s.isEmpty()),
            "无 industry history 时行业应为空: " + noHistMap);

        // 有历史快照：serial provider 与 batch pipeline 都使用 asOf 历史行业且一致。
        industry.record(a, "旧行业", LocalDate.of(2024, 1, 1));
        industry.record(a, "新行业", LocalDate.of(2025, 10, 1));
        industry.record(b, "旧行业", LocalDate.of(2024, 1, 1));
        var expected = Map.of(a, "旧行业", b, "旧行业");
        assertEquals(expected, industry.snapshotAt(asOf));
        var batch = pipeline.computeAsOf(asOf, ScoringProfile.MOMENTUM);
        var batchMap = new LinkedHashMap<String, String>();
        for (var e : batch) batchMap.put(e.getKey().code(), e.getKey().industry());
        for (var e : expected.entrySet()) {
            assertEquals(e.getValue(), batchMap.get(e.getKey()),
                "batch industry 应取 asOf 快照: " + batchMap);
        }

        var strat = new CaptureStrategy("momentum");
        var serialProvider = new ScoringSignalProvider(strat, idx, eng, kline, fin, sector,
            null, null, null, null, Map.of(), industry);
        serialProvider.evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 10.0)),
            List.of(), 1_000_000);
        var serialMap = new LinkedHashMap<String, String>();
        for (var s : strat.ranked) serialMap.put(s.code(), s.industry());
        assertEquals(batchMap, serialMap, "serial 与 batch 行业应一致");
        assertEquals(expected, serialMap, "serial industry 应来自 asOf 快照");
    }

    // ── B1: loadScoreCache 必填核心字段/完整行诊断字段保留 ──────

    @Test
    void scoreCacheRequiresAllCoreFieldsAndPreservesCompleteDiagnosticFields() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 10, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600061";
        String b = "600062";
        seedRawStock(a, dates, 10.0, 1.002, 1.0);
        seedRawStock(b, dates, 12.0, 1.001, 1.0);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        seedFund(b, 1.5, 4.0, 800.0, 150.0);
        writeStocks(a, "甲", b, "乙");
        universe.snapshot(asOf.minusDays(5), new LinkedHashMap<>(Map.of(a, "甲", b, "乙")));
        var idx = new StockInfoIndex(null, universe);
        var sector = new SectorHeatService();
        var eng = engine(sector);
        var strat0 = new CaptureStrategy("aigu");
        new ScoringSignalProvider(strat0, idx, eng, kline, fin, sector, null,
            null, null, null, Map.of(), null)
            .evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 12.0)), List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(strat0.ranked));
        Path cacheFile = onlyCacheFile(DataLayout.outputsDir().resolve("score-cache"));

        // 完整 StockScore（含全部诊断字段）。
        var complete = new StockScore("600099", "完整股", "行业全",
            11, 22, 33, 44, 55, 66, 77, 88, 99, 101, 102,
            Map.of(Factor.PE, 12.5, Factor.PB, 1.8),
            Map.of("aigu", 0.9, "momentum", 1.0),
            Map.of("aigu", List.of("ROADMAP"), "momentum", List.of()),
            Map.of("aigu", Map.of("MOMENTUM", 10.5), "momentum", Map.of("MOMENTUM", 9.5)));
        String completeLine = JsonUtils.toJson(complete.toJson());

        String validCoreNoDiagnostics = "{\"code\":\"600098\",\"techScore\":1,"
            + "\"fundamentalScore\":2,\"sentimentScore\":3,\"flowScore\":4,"
            + "\"valueScore\":5,\"momentumScore\":6,\"garpScore\":7,"
            + "\"valuationScore\":8,\"aiguScore\":9}";
        List<String> badLines = List.of(
            // 只含 1 个核心字段
            "{\"code\":\"600091\",\"techScore\":50}",
            // 缺任一核心字段（缺 garpScore）
            "{\"code\":\"600092\",\"techScore\":1,\"fundamentalScore\":2,"
                + "\"sentimentScore\":3,\"flowScore\":4,\"valueScore\":5,"
                + "\"momentumScore\":6,\"valuationScore\":8,\"aiguScore\":9}",
            // 非有限核心字段
            completeLine.replaceFirst("\"momentumScore\"\\s*:\\s*[0-9.]+",
                "\"momentumScore\":\"Infinity\""),
            // 缺 code
            completeLine.replace("\"code\":\"600099\",", ""),
            // roadmapStage / entryTimingScore 非有限
            completeLine.replaceFirst("\"roadmapStage\"\\s*:\\s*[0-9.]+",
                "\"roadmapStage\":\"NaN\""),
            completeLine.replaceFirst("\"entryTimingScore\"\\s*:\\s*[0-9.]+",
                "\"entryTimingScore\":\"NaN\"")
        );
        // 全部有效行（无坏行）：命中缓存并保留完整诊断字段。
        Files.writeString(cacheFile, completeLine + "\n" + validCoreNoDiagnostics + "\n",
            StandardCharsets.UTF_8);
        var stratClean = new CaptureStrategy("aigu");
        new ScoringSignalProvider(stratClean, idx, eng, kline, fin, sector, null,
            null, null, null, Map.of(), null)
            .evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 12.0)), List.of(), 1_000_000);
        var byCode = new LinkedHashMap<String, StockScore>();
        for (var s : stratClean.ranked) byCode.put(s.code(), s);
        assertEquals(Set.of("600099", "600098"), byCode.keySet(),
            "无坏行缓存应命中并保留两个完整行");
        var s = byCode.get("600099");
        assertEquals("完整股", s.name());
        assertEquals("行业全", s.industry());
        assertEquals(11, s.techScore(), 1e-9);
        assertEquals(22, s.fundamentalScore(), 1e-9);
        assertEquals(33, s.sentimentScore(), 1e-9);
        assertEquals(44, s.flowScore(), 1e-9);
        assertEquals(55, s.valueScore(), 1e-9);
        assertEquals(66, s.momentumScore(), 1e-9);
        assertEquals(77, s.garpScore(), 1e-9);
        assertEquals(88, s.valuationScore(), 1e-9);
        assertEquals(99, s.roadmapStage(), 1e-9);
        assertEquals(101, s.aiguScore(), 1e-9);
        assertEquals(102, s.entryTimingScore(), 1e-9);
        assertEquals(12.5, s.valuationFactors().get(Factor.PE), 1e-9);
        assertEquals(1.8, s.valuationFactors().get(Factor.PB), 1e-9);
        assertEquals(0.9, s.scoreCoverage().get("aigu"), 1e-9);
        assertEquals(List.of("ROADMAP"), s.missingFactors().get("aigu"));
        assertEquals(10.5, s.factorContributions().get("aigu").get("MOMENTUM"), 1e-9);

        // 混合坏行：任意坏行使整文件失效 -> 重算全量 A/B（不返回有效子集）。
        StringBuilder mixed = new StringBuilder();
        for (String l : badLines) mixed.append(l).append('\n');
        mixed.append(validCoreNoDiagnostics).append('\n');
        mixed.append(completeLine).append('\n');
        Files.writeString(cacheFile, mixed.toString(), StandardCharsets.UTF_8);
        var stratMixed = new CaptureStrategy("aigu");
        new ScoringSignalProvider(stratMixed, idx, eng, kline, fin, sector, null,
            null, null, null, Map.of(), null)
            .evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 12.0)), List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(stratMixed.ranked),
            "混合坏行必须整文件失效并重算全量");

        // 全坏行：load 返回空并重算 A/B，写回有效缓存。
        Files.writeString(cacheFile, String.join("\n", badLines) + "\n",
            StandardCharsets.UTF_8);
        var stratAllBad = new CaptureStrategy("aigu");
        new ScoringSignalProvider(stratAllBad, idx, eng, kline, fin, sector, null,
            null, null, null, Map.of(), null)
            .evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 12.0)), List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(stratAllBad.ranked), "全坏行应触发重算全量");
        var rewritten = Files.readAllLines(cacheFile, StandardCharsets.UTF_8).stream()
            .filter(l -> !l.isBlank()).toList();
        assertFalse(rewritten.isEmpty());
        for (String line : rewritten) {
            var o = JsonUtils.parseObject(line);
            assertNotNull(o);
            for (String core : List.of("techScore", "fundamentalScore", "sentimentScore",
                    "flowScore", "valueScore", "momentumScore", "garpScore",
                    "valuationScore", "aiguScore")) {
                assertTrue(o.get(core) instanceof Number, "重算行应含核心字段 " + core);
            }
        }
    }

    private static Set<String> codes(List<StockScore> ranked) {
        var out = new LinkedHashSet<String>();
        for (var s : ranked) out.add(s.code());
        return out;
    }

    private static Path onlyCacheFile(Path root) throws Exception {
        if (!Files.isDirectory(root)) fail("cache dir missing: " + root);
        try (var s = Files.list(root)) {
            var list = s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList();
            assertEquals(1, list.size(), "应只有一个 score cache 文件: " + list);
            return list.get(0);
        }
    }

    // ── B2: FactorPanelStore.load revision supplier 一致 + legacy @Deprecated ──

    @Test
    @SuppressWarnings({"unchecked", "deprecation"})
    void panelLoadCapturesSingleRevisionAndLegacyMethodsStayUsable() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var row = new FactorPanel.Row("600001", Map.of(Factor.MOMENTUM, 50.0), true,
            false, false, true, true, true, 0.1);
        Path root = dir.resolve("panel-load-rev");
        var publicStore = new FactorPanelStore(root, "r1", true);
        var panelR1 = new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, asOf, "r1",
            Map.of("600001", row));
        assertTrue(publicStore.save(panelR1));

        // supplier 每次调用先 r1 后 r2：load 仅捕获一次，返回的 dataRevision 与读取文件一致。
        var calls = new AtomicInteger();
        java.util.function.Supplier<String> flapping = () ->
            calls.getAndIncrement() == 0 ? "r1" : "r2";
        var ctor = FactorPanelStore.class.getDeclaredConstructor(
            Path.class, java.util.function.Supplier.class, boolean.class);
        ctor.setAccessible(true);
        var flappyStore = ctor.newInstance(root, flapping, true);
        var loaded = flappyStore.load(asOf, 90, "");
        assertTrue(loaded.isPresent(), "load 应读取 r1 文件");
        assertEquals("r1", loaded.get().dataRevision(),
            "load 返回 dataRevision 必须与读取文件路径同一次 revision 快照");
        assertEquals(1, calls.get(), "load 只应读取一次 revision: calls=" + calls.get());

        // supplier 切换到 r2 后：load 读 r2 路径不存在 → empty（不得读 r1 冒充 r2）。
        var cur = new AtomicReference<>("r1");
        java.util.function.Supplier<String> mutable = cur::get;
        var mutableStore = ctor.newInstance(root, mutable, true);
        assertTrue(mutableStore.load(asOf, 90, "").isPresent());
        cur.set("r2");
        assertTrue(mutableStore.load(asOf, 90, "").isEmpty(),
            "revision 切换 r2 后 load 必须按 r2 路径，r1 不得命中");
        var panelR2 = new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, asOf, "r2",
            Map.of("600001", row));
        assertTrue(mutableStore.save(panelR2));
        var r2Loaded = mutableStore.load(asOf, 90, "").orElseThrow();
        assertEquals("r2", r2Loaded.dataRevision(), "load 返回 dataRevision 应与 r2 文件一致");

        // 2 参 legacy load/exists 已移除；3 参 expected universe 校验生效（legacy panel universe=""）。
        assertTrue(publicStore.exists(asOf, 90, ""));
        var legacy = publicStore.load(asOf, 90, "");
        assertTrue(legacy.isPresent());
        assertEquals("r1", legacy.get().dataRevision());
        assertTrue(publicStore.exists(asOf, 90, ""));
        assertFalse(publicStore.exists(asOf, 90, "other-universe"));
    }

    // ── B3: 瞬时输入指纹同样进入 custom cache key ───────────────

    @Test
    void customScoreCacheKeyMissesOnNewsFundflowAndSectorChanges() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 11, 10);
        var dates = tradingDaysEnding(asOf, 160);
        String code = "600071";
        seedRawStock(code, dates, 10.0, 1.002, 1.0);
        seedFund(code, 2.0, 5.0, 1000.0, 200.0);
        writeStocks(code, "甲");
        universe.snapshot(asOf.minusDays(5), new LinkedHashMap<>(Map.of(code, "甲")));

        Path hist = DataLayout.cacheDir().resolve("stock_info_history.jsonl");
        Files.writeString(hist, "{\"code\":\"" + code + "\",\"effectiveFrom\":\"2024-01-01\","
            + "\"conceptTags\":[\"板块X\"]}\n", StandardCharsets.UTF_8);
        Files.writeString(DataLayout.cacheDir().resolve("stock_info.jsonl"),
            "{\"code\":\"" + code + "\",\"conceptTags\":[\"板块X\"]}\n", StandardCharsets.UTF_8);
        Path sectorDir = DataLayout.cacheDir().resolve("sectors");
        Files.createDirectories(sectorDir);
        Path sectorFile = sectorDir.resolve("eastmoney_concept.jsonl");
        Files.writeString(sectorFile, "{\"date\":\"" + asOf + "\",\"snapshot\":[{\"name\":\"板块X\","
            + "\"changePct\":5.0,\"stockCount\":10}]}\n", StandardCharsets.UTF_8);

        Path newsFile = news.directory().resolve(code + ".jsonl");
        Path flowFile = flow.directory().resolve(code + ".jsonl");
        Files.writeString(newsFile,
            "{\"date\":\"2025-11-01\",\"title\":\"公告\",\"text\":\"日常经营\"}\n",
            StandardCharsets.UTF_8);
        Files.writeString(flowFile,
            "{\"date\":\"2025-11-01\",\"content\":\"主力流入\"}\n", StandardCharsets.UTF_8);

        var registry = new FactorDslRegistry(dir.resolve("custom-registry"));
        assertTrue(registry.createDraft("fa", "fa", "", "factor fa { value: close; }",
            List.of(), "u").ok());
        assertTrue(registry.markValidated("fa", 1, "v").ok());
        var panels = new CustomFactorPanelStore(dir.resolve("custom-panels"), registry,
            () -> "r1");
        panels.write(panels.key("custom:fa@1", Map.of(), "CN"), asOf.toString(),
            Map.of(code, 77.0));
        var profile = new CustomScoringProfile("pc", "pc", Map.of("custom:fa@1", 1.0));
        var scorer = new DefaultCustomFactorScorer();
        var idx = new StockInfoIndex(null, universe);
        Path customCache = DataLayout.outputsDir().resolve("score-cache").resolve("custom");

        var strat0 = new CaptureStrategy("momentum");
        var sector0 = new SectorHeatService();
        var eng0 = engine(sector0);
        new ScoringSignalProvider(strat0, idx, eng0, kline, fin, sector0)
            .withCustomScoring(profile, scorer, panels, Map.of())
            .evaluate(asOf, snapshot(asOf, Map.of(code, 10.0)), List.of(), 1_000_000);
        assertEquals(1, strat0.ranked.size(), "custom 基线应评分成功: " + strat0.ranked);
        double baseScore = strat0.ranked.get(0).compositeFor("momentum");
        assertEquals(1, countJsonl(customCache), "custom 基线应写 1 个缓存");

        // 未改动：新 provider 命中同一 custom cache（不新增文件、结果一致）。
        Thread.sleep(20);
        var stratSame = new CaptureStrategy("momentum");
        var sectorSame = new SectorHeatService();
        new ScoringSignalProvider(stratSame, idx, engine(sectorSame), kline, fin, sectorSame)
            .withCustomScoring(profile, scorer, panels, Map.of())
            .evaluate(asOf, snapshot(asOf, Map.of(code, 10.0)), List.of(), 1_000_000);
        assertEquals(1, countJsonl(customCache), "未改动应命中 custom cache");
        assertEquals(baseScore, stratSame.ranked.get(0).compositeFor("momentum"), 1e-9);

        // 仅改 news 文件 → custom cache key 变化（miss）。
        Thread.sleep(20);
        Files.writeString(newsFile,
            "{\"date\":\"2025-11-01\",\"title\":\"重大利好订单增长\",\"text\":\"盈利改善\"}\n",
            StandardCharsets.UTF_8);
        new ScoringSignalProvider(new CaptureStrategy("momentum"), idx,
            engine(new SectorHeatService()), kline, fin, new SectorHeatService())
            .withCustomScoring(profile, scorer, panels, Map.of())
            .evaluate(asOf, snapshot(asOf, Map.of(code, 10.0)), List.of(), 1_000_000);
        assertEquals(2, countJsonl(customCache), "仅改 news 文件 custom cache 必须 miss");

        // 仅改 fundflow 文件 → miss。
        Thread.sleep(20);
        Files.writeString(flowFile,
            "{\"date\":\"2025-11-01\",\"content\":\"主力流出明显\"}\n", StandardCharsets.UTF_8);
        new ScoringSignalProvider(new CaptureStrategy("momentum"), idx,
            engine(new SectorHeatService()), kline, fin, new SectorHeatService())
            .withCustomScoring(profile, scorer, panels, Map.of())
            .evaluate(asOf, snapshot(asOf, Map.of(code, 10.0)), List.of(), 1_000_000);
        assertEquals(3, countJsonl(customCache), "仅改 fundflow 文件 custom cache 必须 miss");

        // 仅改 sector 文件 → miss。
        Thread.sleep(20);
        Files.writeString(sectorFile, "{\"date\":\"" + asOf + "\",\"snapshot\":[{\"name\":\"板块X\","
            + "\"changePct\":-5.0,\"stockCount\":10}]}\n", StandardCharsets.UTF_8);
        new ScoringSignalProvider(new CaptureStrategy("momentum"), idx,
            engine(new SectorHeatService()), kline, fin, new SectorHeatService())
            .withCustomScoring(profile, scorer, panels, Map.of())
            .evaluate(asOf, snapshot(asOf, Map.of(code, 10.0)), List.of(), 1_000_000);
        assertEquals(4, countJsonl(customCache), "仅改 sectors 文件 custom cache 必须 miss");

        // 再未改动：命中最新 custom cache，不新增。
        new ScoringSignalProvider(new CaptureStrategy("momentum"), idx,
            engine(new SectorHeatService()), kline, fin, new SectorHeatService())
            .withCustomScoring(profile, scorer, panels, Map.of())
            .evaluate(asOf, snapshot(asOf, Map.of(code, 10.0)), List.of(), 1_000_000);
        assertEquals(4, countJsonl(customCache), "未再改动应命中最新 custom cache");
    }

    private static int countJsonl(Path root) throws Exception {
        if (!Files.isDirectory(root)) return 0;
        try (var s = Files.list(root)) {
            return (int) s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).count();
        }
    }
}
