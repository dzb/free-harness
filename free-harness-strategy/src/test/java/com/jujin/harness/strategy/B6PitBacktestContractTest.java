package com.jujin.harness.strategy;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.engine.SignalProvider;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.kernel.FactorPanelRevision;
import com.jujin.harness.market.CalibrationSettings;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.IndustryHistoryStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.UniverseHistoryStore;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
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
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** B6 独立回归：PIT QFQ/宇宙/概念行业、标定隔离、缓存复现、停牌 exact-day。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6PitBacktestContractTest {

    private static final List<String> SANDBOX_KEYS = List.of(
        "harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir", "factor.panel.enabled");
    private static final List<String> CAL_KEYS = List.of(
        "value.valuationMin", "value.classOn", "value.classDiv", "value.classCheap",
        "aigu.weight.chipProfit");

    @TempDir
    Path dir;

    private final Map<String, String> oldProps = new LinkedHashMap<>();
    private Database db;
    private KLineStore kline;
    private AdjustmentFactorStore factorStore;
    private FundamentalsStore fin;
    private CorporateEventStore events;
    private UniverseHistoryStore universe;
    private IndustryHistoryStore industry;
    private NewsCache news;
    private FundFlowCache flow;
    private SectorHeatService sector;

    @BeforeEach
    void setUp() throws Exception {
        for (String k : concat(SANDBOX_KEYS, CAL_KEYS)) oldProps.put(k, System.getProperty(k));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        Files.createDirectories(DataLayout.cacheDir());
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("b6.db") + "?busy_timeout=10000", "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        kline = new KLineStore(db, factorStore);
        fin = new FundamentalsStore(db);
        events = new CorporateEventStore(db);
        universe = new UniverseHistoryStore(db);
        industry = new IndustryHistoryStore(db);
        news = new NewsCache();
        flow = new FundFlowCache();
        sector = new SectorHeatService();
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

    private static List<String> concat(List<String> a, List<String> b) {
        var out = new ArrayList<String>(a);
        out.addAll(b);
        return out;
    }

    private FactorEngine engine(CorporateEventStore ev) {
        return new FactorEngine(kline, fin, flow, news, sector, null, ev);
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

    private List<KLineBar> bars(List<LocalDate> dates, double start, double growth, long amount) {
        var out = new ArrayList<KLineBar>();
        BigDecimal prev = null;
        for (int i = 0; i < dates.size(); i++) {
            double c = start * Math.pow(growth, i);
            BigDecimal p = BigDecimal.valueOf(c).setScale(4, RoundingMode.HALF_UP);
            if (prev == null) prev = p;
            out.add(new KLineStore.Bar(dates.get(i), p, p, p, p, 20_000_000L,
                BigDecimal.valueOf(amount), KLineStore.ADJUST_NONE));
            prev = p;
        }
        return out;
    }

    private void seedStock(String code, List<LocalDate> dates, double start, double growth) {
        kline.upsert(bars(dates, start, growth, 200_000_000L), code, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        var fs = new ArrayList<AdjustmentFactorStore.Factor>();
        for (LocalDate d : dates) fs.add(new AdjustmentFactorStore.Factor(d, BigDecimal.ONE));
        factorStore.upsertFactors(code, Market.CN, fs);
    }

    private static FundamentalsClient.FinIndicator annual(String codeEps, double eps, double bps,
                                                           double revenue, double profit) {
        return new FundamentalsClient.FinIndicator(
            "2024-12-31", "2025-02-01", "年报",
            revenue, 10.0, profit, 10.0, 40.0, 20.0, 15.0, 10.0,
            eps, bps, 30.0, 2.0, 2.0, 1_000_000_000.0, 500_000_000.0);
    }

    private void seedFund(String code, double eps, double bps, double revenue, double profit) {
        fin.upsert(code, List.of(annual(code, eps, bps, revenue, profit)));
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

    // ── 1. QFQ PIT ────────────────────────────────────────────────

    @Test
    void qfqPitKeepsValuationFactorsAndRankingWhileLegacyChanges() {
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600001";
        String b = "600002";
        seedStock(a, dates, 10.0, 1.0);
        seedStock(b, dates, 10.0, 1.0);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);   // PE 5, PB 2, PS 1.0
        seedFund(b, 1.5, 4.0, 700.0, 150.0);    // PE 6.67, PB 2.5, PS 1.43
        events.upsertEvents(a, Market.CN, List.of(new CorporateEventStore.CorporateEvent(
            LocalDate.of(2025, 1, 15), new BigDecimal("0.4"), BigDecimal.ZERO,
            BigDecimal.ZERO, BigDecimal.ZERO, "manual")));
        events.upsertEvents(b, Market.CN, List.of(new CorporateEventStore.CorporateEvent(
            LocalDate.of(2025, 1, 15), new BigDecimal("0.25"), BigDecimal.ZERO,
            BigDecimal.ZERO, BigDecimal.ZERO, "manual")));

        var eng = engine(events);
        var idA = com.jujin.harness.market.StockIdentity.of(a, "测试A", Market.CN);
        var idB = com.jujin.harness.market.StockIdentity.of(b, "测试B", Market.CN);
        var fA0 = eng.compute(idA, asOf);
        var fB0 = eng.compute(idB, asOf);
        for (Factor f : List.of(Factor.PE, Factor.PB, Factor.PS, Factor.DIVIDEND)) {
            assertTrue(fA0.has(f), "seed A 缺因子 " + f);
            assertTrue(fB0.has(f), "seed B 缺因子 " + f);
            assertNotEquals(fA0.get(f), fB0.get(f), 1e-9, "初始 A/B " + f + " 应有排名差异");
        }

        // asOf 后插入 A 的送转事件与对应因子重写（历史因子变 2，除权后 1）+ 未来 bar。
        LocalDate exDate = LocalDate.of(2025, 7, 15);
        events.upsertEvents(a, Market.CN, List.of(
            new CorporateEventStore.CorporateEvent(exDate, BigDecimal.ZERO,
                new BigDecimal("10"), BigDecimal.ZERO, BigDecimal.ZERO, "manual"),
            new CorporateEventStore.CorporateEvent(LocalDate.of(2025, 8, 1),
                new BigDecimal("1.0"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "manual")));
        var rewritten = new ArrayList<AdjustmentFactorStore.Factor>();
        for (LocalDate d : dates) {
            rewritten.add(new AdjustmentFactorStore.Factor(d, new BigDecimal("2")));
        }
        LocalDate futureDate = LocalDate.of(2025, 7, 16);
        rewritten.add(new AdjustmentFactorStore.Factor(futureDate, BigDecimal.ONE));
        factorStore.upsertFactors(a, Market.CN, rewritten);
        kline.upsert(List.of(new KLineStore.Bar(futureDate, new BigDecimal("6"),
            new BigDecimal("6"), new BigDecimal("6"), new BigDecimal("6"), 1_000_000L,
            new BigDecimal("6000000"), KLineStore.ADJUST_NONE)), a, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        eng.resetRunCaches();

        // PIT：未来事件被抵消，四因子不变；旧全历史 QFQ 口径（asOf=null）价格翻倍、四因子改变。
        var fA1 = eng.compute(idA, asOf);
        var fB1 = eng.compute(idB, asOf);
        for (Factor f : List.of(Factor.PE, Factor.PB, Factor.PS, Factor.DIVIDEND)) {
            assertEquals(fA0.get(f), fA1.get(f), 1e-9, "PIT A " + f + " 不得被未来事件污染");
            assertEquals(fB0.get(f), fB1.get(f), 1e-9, "PIT B " + f + " 不得变化");
            assertEquals(Integer.signum(Double.compare(fA0.get(f), fB0.get(f))),
                Integer.signum(Double.compare(fA1.get(f), fB1.get(f))),
                "PIT 排名应稳定: " + f);
        }
        var legacyBarsA = kline.query(a, Market.CN, KLineStore.Period.DAILY,
            asOf.minusDays(400), asOf, KLineStore.ADJUST_QFQ);
        assertEquals(0, new BigDecimal("20").compareTo(legacyBarsA.get(legacyBarsA.size() - 1).close()),
            "旧口径全历史 QFQ 应乘上未来重写因子");
        var legacyA = eng.compute(idA, asOf, legacyBarsA, fin.queryHistory(a, asOf, 90, 16));
        for (Factor f : List.of(Factor.PE, Factor.PB, Factor.PS, Factor.DIVIDEND)) {
            assertNotEquals(fA0.get(f), legacyA.get(f), 1e-9,
                "旧全历史 QFQ 口径 " + f + " 应随未来除权变化");
            assertEquals(-Integer.signum(Double.compare(fA0.get(f), fB0.get(f))),
                Integer.signum(Double.compare(legacyA.get(f), fB1.get(f))),
                "旧口径 A/B " + f + " 排名应翻转（对照证明 PIT 必要）");
        }

        // query(..., QFQ, asOf) 与 batchQuery(..., QFQ, asOf) 一致，t>asOf 不返回。
        LocalDate farTo = asOf.plusDays(200);
        LocalDate from = asOf.minusDays(60);
        var pitBars = kline.query(a, Market.CN, KLineStore.Period.DAILY, from, farTo,
            KLineStore.ADJUST_QFQ, asOf);
        assertFalse(pitBars.isEmpty());
        assertTrue(pitBars.stream().allMatch(x -> !x.date().isAfter(asOf)),
            "PIT query 不得返回 t>asOf: " + pitBars.get(pitBars.size() - 1).date());
        assertTrue(pitBars.stream().noneMatch(x -> x.date().equals(futureDate)));
        assertEquals(0, new BigDecimal("10").compareTo(pitBars.get(pitBars.size() - 1).close()));
        var batch = kline.batchQuery(Market.CN, KLineStore.Period.DAILY, from, farTo,
            KLineStore.ADJUST_QFQ, asOf);
        var batchA = batch.forCode(a);
        assertEquals(pitBars.size(), batchA.size(), "batchQuery 与 query PIT 行数一致");
        for (int i = 0; i < pitBars.size(); i++) {
            assertEquals(pitBars.get(i).date(), batchA.get(i).date());
            assertEquals(0, pitBars.get(i).close().compareTo(batchA.get(i).close()),
                "batchQuery 与 query PIT 收盘价一致");
            assertTrue(!batchA.get(i).date().isAfter(asOf));
        }
        var legacyWithFuture = kline.query(a, Market.CN, KLineStore.Period.DAILY, from, farTo,
            KLineStore.ADJUST_QFQ);
        assertTrue(legacyWithFuture.stream().anyMatch(x -> x.date().equals(futureDate)),
            "旧口径应含未来 bar 对照");
    }

    // ── 2. 标定隔离 ────────────────────────────────────────────────

    private static StockScore score(String code, double value, double fund, double val) {
        return new StockScore(code, "测试股", "行业", 50, fund, 50, 50, value, 50, 50, val,
            50, 50);
    }

    private static MarketSnapshot snapshot(LocalDate date, Map<String, Double> prices) {
        var susp = new HashMapSusp(prices);
        return new MarketSnapshot(date, Market.CN, prices, Map.of(), susp.map(),
            0, 0, 60, 0, 2, null, c -> List.of(), MarketSnapshot.PHASE_FULL);
    }

    /** 小工具：避免为测试复制过多样板。 */
    private static final class HashMapSusp {
        private final Map<String, Double> prices;
        HashMapSusp(Map<String, Double> prices) { this.prices = prices; }
        Map<String, Boolean> map() {
            var m = new LinkedHashMap<String, Boolean>();
            prices.keySet().forEach(c -> m.put(c, false));
            return m;
        }
    }

    @Test
    void calibrationKnobsAreDynamicAndIsolateDecisionsPanelAndScoreCache() throws Exception {
        // 2a. GateRules 动态读取 value.classOn / classDiv，并反映到 fingerprint。
        var factors = StockFactors.of(Map.of(
            Factor.PE, 10.0, Factor.PB, 20.0, Factor.PS, 30.0,
            Factor.DIVIDEND, 10.0, Factor.ROE, 25.0));
        try {
            assertEquals(GateRules.ValueClassReject.DIVIDEND_TOO_LOW,
                GateRules.valueClassRejectReason(factors));
            String fpDefault = CalibrationSettings.fingerprint("value.", "aigu.", "collect.");
            System.setProperty("value.classOn", "0");
            assertEquals(GateRules.ValueClassReject.OFF, GateRules.valueClassRejectReason(factors));
            assertTrue(GateRules.valueClassPass(factors));
            assertNotEquals(fpDefault,
                CalibrationSettings.fingerprint("value.", "aigu.", "collect."),
                "classOn 变化必须改变标定指纹");
            System.clearProperty("value.classOn");
            System.setProperty("value.classDiv", "5");
            assertEquals(GateRules.ValueClassReject.PASS, GateRules.valueClassRejectReason(factors));
        } finally {
            System.clearProperty("value.classDiv");
            if (oldProps.get("value.classOn") != null) {
                System.setProperty("value.classOn", oldProps.get("value.classOn"));
            } else System.clearProperty("value.classOn");
        }

        // 2b. 同 asOf 下 value.valuationMin 45 vs 95 产生不同入场结果。
        LocalDate d0 = LocalDate.of(2025, 1, 6);
        var ranked = List.of(score("600100", 80, 80, 60));
        var snap = snapshot(d0, Map.of("600100", 10.0));
        ValueStrategy vs45;
        ValueStrategy vs95;
        System.setProperty("value.valuationMin", "45");
        vs45 = new ValueStrategy(ValueParams.defaults());
        System.setProperty("value.valuationMin", "95");
        vs95 = new ValueStrategy(ValueParams.defaults());
        System.clearProperty("value.valuationMin");
        var orders45 = vs45.evaluate(d0, snap, List.of(), 1_000_000, ranked);
        var orders95 = vs95.evaluate(d0, snap, List.of(), 1_000_000, ranked);
        assertTrue(orders45.stream().anyMatch(o -> o instanceof Order.Enter),
            "valuationMin=45 时 valuationScore=60 应入场: " + orders45);
        assertFalse(orders95.stream().anyMatch(o -> o instanceof Order.Enter),
            "valuationMin=95 时同一候选不得入场: " + orders95);

        // 2c. 面板 marker 绑定 calibration：变化后不命中旧 panel；save revision 不一致拒绝。
        LocalDate pd = LocalDate.of(2025, 1, 2);
        Path panelRoot = dir.resolve("panel-cal");
        var store = new FactorPanelStore(panelRoot, "r1", true);
        var row = new FactorPanel.Row("600100", Map.of(Factor.MOMENTUM, 60.0), true,
            false, false, true, true, true, 0.1);
        var panel = new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, pd, "r1",
            Map.of("600100", row));
        store.save(panel);
        assertTrue(store.exists(pd, 90, ""), "同标定下 panel 应可命中");
        try {
            System.setProperty("value.classOn", "0");
            assertFalse(store.exists(pd, 90, ""), "标定变化后旧 panel marker 不得命中");
            assertTrue(store.load(pd, 90, "").isEmpty(), "标定变化后 load 也必须 miss");
            var other = new FactorPanelStore(panelRoot, "r1", true);
            assertTrue(other.load(pd, 90, "").isEmpty());
        } finally {
            System.clearProperty("value.classOn");
        }
        assertTrue(store.exists(pd, 90, ""), "恢复标定后原 marker 仍匹配");
        var mismatchStore = new FactorPanelStore(dir.resolve("panel-rev"), "r1", true);
        var wrongRev = new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, pd, "r2",
            Map.of("600100", row));
        mismatchStore.save(wrongRev);
        assertFalse(mismatchStore.exists(pd, 90, ""), "save 时 dataRevision 不一致必须拒绝写入");
        assertFalse(Files.exists(mismatchStore.file(pd, 90)));

        // 2d. AIGU 权重动态 + score cache 文件名隔离 + 损坏缓存不崩并重算。
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600001";
        String b = "600002";
        String c = "600003";
        seedStock(a, dates, 10.0, 1.003);
        seedStock(b, dates, 10.0, 1.0);
        seedStock(c, dates, 10.0, 0.997);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        seedFund(b, 1.5, 4.0, 800.0, 150.0);
        seedFund(c, 1.0, 3.0, 600.0, 100.0);
        writeStocks(a, "甲", b, "乙", c, "丙");
        var idx = new StockInfoIndex(null);
        var eng = engine(null);

        var synth = StockFactors.of(Map.of(
            Factor.CHIP_PROFIT, 80.0, Factor.MOMENTUM, 20.0, Factor.OVERHEAD_PRESSURE, 30.0));
        String fpDefault = CalibrationSettings.fingerprint("value.", "aigu.", "collect.");
        double scoreBefore = ScoringProfile.AIGU.score(synth);
        String profFpBefore = ScoringProfile.AIGU.cacheFingerprint();

        var stratA = new CaptureStrategy("aigu");
        var provA = new ScoringSignalProvider(stratA, idx, eng, kline, fin, sector, null);
        provA.evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 10.0, c, 10.0)),
            List.of(), 1_000_000);
        assertFalse(stratA.ranked.isEmpty(), "序列评分应产出候选");
        Path cacheDir = DataLayout.outputsDir().resolve("score-cache");
        var filesA = listFiles(cacheDir);
        assertFalse(filesA.isEmpty(), "应写入 score cache");
        Path fileA = filesA.stream().filter(p -> p.getFileName().toString().contains("_" + fpDefault + "_"))
            .findFirst().orElse(null);
        assertNotNull(fileA, "cache 文件名应含标定指纹 " + fpDefault + ": " + filesA);

        String fpB;
        double scoreAfter;
        try {
            System.setProperty("aigu.weight.chipProfit", "0.55");
            fpB = CalibrationSettings.fingerprint("value.", "aigu.", "collect.");
            scoreAfter = ScoringProfile.AIGU.score(synth);
            assertNotEquals(fpDefault, fpB, "aigu 旋钮变化应改变标定指纹");
            assertNotEquals(scoreBefore, scoreAfter, 1e-9, "AIGU score 应动态读取新权重");
            assertNotEquals(profFpBefore, ScoringProfile.AIGU.cacheFingerprint());

            var stratB = new CaptureStrategy("aigu");
            var provB = new ScoringSignalProvider(stratB, idx, eng, kline, fin, sector, null);
            provB.evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 10.0, c, 10.0)),
                List.of(), 1_000_000);
            assertFalse(stratB.ranked.isEmpty());
            var filesB = listFiles(cacheDir);
            Path fileB = filesB.stream()
                .filter(p -> p.getFileName().toString().contains("_" + fpB + "_"))
                .findFirst().orElse(null);
            assertNotNull(fileB, "新标定应写独立 score cache 文件: " + filesB);
            assertNotEquals(fileA, fileB, "不同标定不得共用同一 cache 文件");
        } finally {
            System.clearProperty("aigu.weight.chipProfit");
        }

        // 标定 A 的缓存损坏（坏 JSON + 坏类型）：不抛异常，返回重算结果并写回有效 JSON。
        Files.writeString(fileA, "{broken-json\n{\"code\":123,\"techScore\":\"oops\"}\n",
            StandardCharsets.UTF_8);
        provA.resetRunCaches();
        assertDoesNotThrow(() -> provA.evaluate(asOf,
            snapshot(asOf, Map.of(a, 10.0, b, 10.0, c, 10.0)), List.of(), 1_000_000));
        var capturedCodes = stratA.ranked.stream().map(StockScore::code).toList();
        assertTrue(capturedCodes.containsAll(List.of(a, b, c)),
            "损坏缓存应触发重算而非返回空: " + capturedCodes);
        var lines = Files.readAllLines(fileA, StandardCharsets.UTF_8);
        assertFalse(lines.isEmpty(), "重算后应写回有效缓存");
        for (String line : lines) {
            if (line.isBlank()) continue;
            assertNotNull(JsonUtils.parseObject(line), "写回缓存每行应为有效 JSON: " + line);
        }
        // 再读有效缓存不应抛异常且结果一致。
        provA.resetRunCaches();
        provA.evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 10.0, c, 10.0)),
            List.of(), 1_000_000);
        assertEquals(capturedCodes, stratA.ranked.stream().map(StockScore::code).toList());

        // clean 缓存/新实例复现：删除全部 score cache 后重新计算，结果一致（第二轮无隐性状态残留）。
        try (var walk = Files.walk(cacheDir)) {
            for (Path f : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                if (Files.isRegularFile(f)) Files.delete(f);
            }
        }
        var stratClean = new CaptureStrategy("aigu");
        var provClean = new ScoringSignalProvider(stratClean, idx, eng, kline, fin, sector, null);
        provClean.evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 10.0, c, 10.0)),
            List.of(), 1_000_000);
        assertEquals(capturedCodes, stratClean.ranked.stream().map(StockScore::code).toList(),
            "清缓存/新实例重算结果应与损坏恢复后一致");
    }

    private static List<Path> listFiles(Path root) throws Exception {
        if (!Files.isDirectory(root)) return List.of();
        try (var s = Files.list(root)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList();
        }
    }

    private static final class CaptureStrategy implements TradingStrategy {
        private final String sid;
        List<StockScore> ranked = List.of();
        CaptureStrategy(String sid) { this.sid = sid; }
        @Override public String strategyId() { return sid; }
        @Override public int scoreRefreshInterval() { return 1; }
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

    // ── 3. Universe PIT + 4. 行业/概念 PIT ────────────────────────

    @Test
    void universeAndIndustryPitAlignAcrossSerialBatchAndPanel() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 2, 10);
        LocalDate later = LocalDate.of(2025, 3, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600001";
        String b = "600002";
        String c = "600003";
        String d = "600004";
        seedStock(a, dates, 10.0, 1.002);
        seedStock(b, dates, 12.0, 1.001);
        seedStock(c, dates, 8.0, 0.999);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        seedFund(b, 1.5, 4.0, 800.0, 150.0);
        seedFund(c, 1.0, 3.0, 600.0, 100.0);
        writeStocks(a, "甲", b, "乙", d, "新丁");
        universe.snapshot(LocalDate.of(2025, 2, 3),
            new LinkedHashMap<>(Map.of(a, "甲", b, "乙", c, "丙")));
        universe.snapshot(LocalDate.of(2025, 3, 3),
            new LinkedHashMap<>(Map.of(a, "甲", b, "乙")));
        var idx = new StockInfoIndex(null, universe);

        var before = idx.allCnCodes(asOf);
        assertTrue(before.containsAll(List.of(a, b, c)), "历史 asOf 必须包含当时成员（含后来退市股）: " + before);
        assertFalse(before.contains(d), "当前新上市股不得进入历史 asOf: " + before);
        var after = idx.allCnCodes(later);
        assertTrue(after.containsAll(List.of(a, b)));
        assertFalse(after.contains(c), "退市后快照不再含 C: " + after);
        assertFalse(after.contains(d));
        var fallback = idx.allCnCodes(LocalDate.of(2024, 6, 3));
        assertTrue(fallback.containsAll(List.of(a, b, d)),
            "无快照历史日期沿用 fallback 当前索引: " + fallback);
        assertNotEquals("COVERED",
            universe.coverage(LocalDate.of(2024, 6, 3), LocalDate.of(2024, 6, 28)).status().name());
        var emptyDb = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("empty-universe.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var emptyHistory = new UniverseHistoryStore(emptyDb);
            var emptyIdx = new StockInfoIndex(null, emptyHistory);
            assertEquals(new LinkedHashSet<>(fallback), new LinkedHashSet<>(emptyIdx.allCnCodes(asOf)),
                "无任何快照时 fallback 当前索引");
            assertEquals("NONE", emptyHistory.coverage(asOf.minusDays(100), asOf).status().name());
        } finally {
            emptyDb.close();
        }

        // 行业历史：asOf 之前旧行业、asOf 之后新行业；serial/batch/panel 均用旧行业。
        industry.record(a, "旧行业", LocalDate.of(2024, 1, 1));
        industry.record(a, "新行业", LocalDate.of(2025, 3, 1));
        industry.record(b, "旧行业", LocalDate.of(2024, 1, 1));
        industry.record(c, "旧行业", LocalDate.of(2024, 1, 1));
        assertEquals("旧行业", industry.industryAt(a, asOf));

        var eng = engine(null);
        var serialStrat = new CaptureStrategy("momentum");
        var serial = new ScoringSignalProvider(serialStrat, idx, eng, kline, fin, sector,
            null, null, null, null, Map.of(), industry);
        serial.evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 12.0, c, 8.0)),
            List.of(), 1_000_000);
        var serialMap = new LinkedHashMap<String, StockScore>();
        for (var s : serialStrat.ranked) serialMap.put(s.code(), s);
        assertEquals(Set.of(a, b, c), serialMap.keySet(), "serial 应评分且仅评分历史宇宙成员: "
            + serialStrat.ranked.stream().map(StockScore::code).toList());
        for (String code : List.of(a, b, c)) {
            assertEquals("旧行业", serialMap.get(code).industry(),
                "serial industry 必须走 IndustryHistoryStore: " + code);
        }

        var pipeline = new BatchFactorPipeline(kline, fin, eng, idx, sector, null, industry);
        var batch = pipeline.computeAsOf(asOf, ScoringProfile.MOMENTUM);
        var batchMap = new LinkedHashMap<String, StockScore>();
        for (var e : batch) batchMap.put(e.getKey().code(), e.getKey());
        assertEquals(serialMap.keySet(), batchMap.keySet(),
            "serial 与 BatchFactorPipeline 评分集合一致（含退市成员、排除当前新股）");
        for (String code : List.of(a, b, c)) {
            assertEquals("旧行业", batchMap.get(code).industry(),
                "batch/panel industry 应走 IndustryHistoryStore: " + code);
        }
        var panel = FactorPanelStore.fromEnvironment().load(asOf, 90, idx.universeFingerprint(asOf));
        assertTrue(panel.isPresent(), "BatchFactorPipeline 应产出并落盘 panel");
        assertEquals(new LinkedHashSet<>(List.of(a, b, c)), panel.get().rows().keySet(),
            "panel 行集合应等于 asOf 宇宙成员");
        var again = pipeline.computeAsOf(asOf, ScoringProfile.MOMENTUM);
        assertEquals(batchMap.keySet(),
            again.stream().map(e -> e.getKey().code()).collect(java.util.stream.Collectors.toSet()),
            "panel 命中路径评分集合应与首次一致");
    }

    @Test
    void conceptTagsUseHistoryAndNeverFallBackToCurrentForHistoricalAsOf() throws Exception {
        Path cache = DataLayout.cacheDir();
        Path info = cache.resolve("stock_info.jsonl");
        Path hist = cache.resolve("stock_info_history.jsonl");
        Files.writeString(info,
            "{\"code\":\"600001\",\"conceptTags\":[\"当前概念\"]}\n"
                + "{\"code\":\"600009\",\"conceptTags\":[\"当前专用\"]}\n",
            StandardCharsets.UTF_8);
        Files.writeString(hist,
            "{\"code\":\"600001\",\"conceptTags\":[\"旧概念\"],"
                + "\"effectiveFrom\":\"2024-01-01T00:00:00Z\"}\n",
            StandardCharsets.UTF_8);
        var svc = new SectorHeatService();
        LocalDate early = LocalDate.of(2025, 1, 10);
        assertEquals(List.of("旧概念"), svc.getConceptTags("600001", early),
            "asOf 命中历史旧分类");
        assertEquals(List.of("旧概念"), svc.getConceptTags("600001", LocalDate.of(2024, 6, 1)),
            "早于新记录仍返回旧记录而非空/当前");
        assertEquals(List.of(), svc.getConceptTags("600009", early),
            "有当前 stock_info 但无 conceptTagHistory 时历史 asOf 必须为空，不得回退当前");
        assertEquals(List.of("当前专用"), svc.getConceptTags("600009"),
            "asOf=null 保持当前 stock_info 行为");

        // asOf 后新增历史记录 + 改当前 stock_info：历史查询仍返回旧；新实例 thereafter 用新；
        // 旧实例缓存需 resetRunCaches 刷新。
        Files.writeString(hist,
            "{\"code\":\"600001\",\"conceptTags\":[\"旧概念\"],"
                + "\"effectiveFrom\":\"2024-01-01T00:00:00Z\"}\n"
                + "{\"code\":\"600001\",\"conceptTags\":[\"新概念\"],"
                + "\"effectiveFrom\":\"2025-06-01T00:00:00Z\"}\n",
            StandardCharsets.UTF_8);
        Files.writeString(info,
            "{\"code\":\"600001\",\"conceptTags\":[\"当前最新\"]}\n", StandardCharsets.UTF_8);
        var svc2 = new SectorHeatService();
        assertEquals(List.of("旧概念"), svc2.getConceptTags("600001", early),
            "新增记录后历史 asOf 仍取当时旧分类");
        assertEquals(List.of("新概念"), svc2.getConceptTags("600001", LocalDate.of(2025, 7, 1)),
            "新 effectiveFrom 后返回新分类");
        assertEquals(List.of("当前最新"), svc2.getConceptTags("600001"),
            "asOf=null 读取更新后的当前分类");
        var staleBeforeReset = svc.getConceptTags("600001", LocalDate.of(2025, 7, 1));
        assertEquals(List.of("旧概念"), staleBeforeReset,
            "旧实例已加载历史缓存 — 尚未 reset 前保持旧缓存快照");
        svc.resetRunCaches();
        assertEquals(List.of("新概念"), svc.getConceptTags("600001", LocalDate.of(2025, 7, 1)),
            "resetRunCaches 后历史缓存必须重新加载");
    }

    // ── 5. 缓存复现/reset + panel revision 竞争 ───────────────────

    @Test
    void cachesAreKeyedByCalibrationRevisionAndCanBeResetReproducibly() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600001";
        seedStock(a, dates, 10.0, 1.001);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        var idA = com.jujin.harness.market.StockIdentity.of(a, "测试A", Market.CN);

        // FactorCache：calibration 或 revision 变化即不命中。
        FactorCache.GLOBAL.clear();
        var vals = new EnumMap<Factor, Double>(Factor.class);
        vals.put(Factor.MOMENTUM, 77.0);
        var stockFactors = StockFactors.of(vals);
        FactorCache.GLOBAL.put(a, asOf, 90, stockFactors);
        assertTrue(FactorCache.GLOBAL.get(a, asOf, 90).isPresent());
        try {
            System.setProperty("value.valuationMin", "88");
            assertTrue(FactorCache.GLOBAL.get(a, asOf, 90).isEmpty(),
                "标定变化后 FactorCache 不得命中旧值");
        } finally {
            System.clearProperty("value.valuationMin");
        }
        assertTrue(FactorCache.GLOBAL.get(a, asOf, 90).isPresent());
        String newRev = FactorPanelRevision.bump(DataLayout.runtimeDir());
        assertNotEquals("r0", newRev);
        assertTrue(FactorCache.GLOBAL.get(a, asOf, 90).isEmpty(),
            "数据修订号变化后 FactorCache 不得命中旧值");
        FactorCache.GLOBAL.clear();

        // FactorEngine dividendEventCache：新增事件在 reset 前不可见（缓存），reset 后生效。
        events.upsertEvents(a, Market.CN, List.of(new CorporateEventStore.CorporateEvent(
            LocalDate.of(2025, 1, 15), new BigDecimal("0.4"), BigDecimal.ZERO,
            BigDecimal.ZERO, BigDecimal.ZERO, "manual")));
        var eng = engine(events);
        var before = eng.compute(idA, asOf);
        assertTrue(before.has(Factor.DIVIDEND));
        events.upsertEvents(a, Market.CN, List.of(new CorporateEventStore.CorporateEvent(
            LocalDate.of(2025, 2, 15), new BigDecimal("0.8"), BigDecimal.ZERO,
            BigDecimal.ZERO, BigDecimal.ZERO, "manual")));
        var cached = eng.compute(idA, asOf);
        assertEquals(before.get(Factor.DIVIDEND), cached.get(Factor.DIVIDEND), 1e-9,
            "未 reset 前应命中 dividendEventCache 旧事件快照");
        eng.resetRunCaches();
        var fresh = eng.compute(idA, asOf);
        assertTrue(fresh.get(Factor.DIVIDEND) > before.get(Factor.DIVIDEND) + 1e-6,
            "resetRunCaches 后应看到新增分红: before=" + before.get(Factor.DIVIDEND)
                + " fresh=" + fresh.get(Factor.DIVIDEND));

        // SectorHeatService resetRunCaches 清概念历史/当前缓存。
        Path info = DataLayout.cacheDir().resolve("stock_info.jsonl");
        Path hist = DataLayout.cacheDir().resolve("stock_info_history.jsonl");
        Files.writeString(info, "{\"code\":\"600002\",\"conceptTags\":[\"当前一\"]}\n",
            StandardCharsets.UTF_8);
        Files.writeString(hist, "{\"code\":\"600002\",\"conceptTags\":[\"历史一\"],"
            + "\"effectiveFrom\":\"2024-01-01T00:00:00Z\"}\n", StandardCharsets.UTF_8);
        var sh = new SectorHeatService();
        assertEquals(List.of("历史一"), sh.getConceptTags("600002", LocalDate.of(2025, 1, 6)));
        assertEquals(List.of("当前一"), sh.getConceptTags("600002", null));
        Files.writeString(info, "{\"code\":\"600002\",\"conceptTags\":[\"当前二\"]}\n",
            StandardCharsets.UTF_8);
        Files.writeString(hist, "{\"code\":\"600002\",\"conceptTags\":[\"历史二\"],"
            + "\"effectiveFrom\":\"2024-06-01T00:00:00Z\"}\n", StandardCharsets.UTF_8);
        assertEquals(List.of("当前一"), sh.getConceptTags("600002", null),
            "未 reset 时当前概念缓存仍为旧值");
        sh.resetRunCaches();
        assertEquals(List.of("当前二"), sh.getConceptTags("600002", null));
        assertEquals(List.of("历史二"), sh.getConceptTags("600002", LocalDate.of(2025, 1, 6)));

        // ScoringSignalProvider.resetRunCaches 清 scoreCache/FactorCache/engine/sector。
        var strat = new CaptureStrategy("momentum");
        var prov = new ScoringSignalProvider(strat, null, eng, null, null, sh, null);
        FactorCache.GLOBAL.put(a, asOf, 90, stockFactors);
        prov.resetRunCaches();
        assertTrue(FactorCache.GLOBAL.get(a, asOf, 90).isEmpty(),
            "provider.resetRunCaches 应清 FactorCache.GLOBAL");
        assertNull(field(prov, "scoreCacheDate"), "scoreCacheDate 应清空");
        assertNull(field(prov, "scoreCache"), "scoreCache 应清空");
    }

    private static Object field(Object target, String name) throws Exception {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    @Test
    void backtestEngineResetsProviderCachesAtRunStart() {
        var resets = new AtomicInteger();
        var provider = new SignalProvider() {
            @Override public void resetRunCaches() { resets.incrementAndGet(); }
            @Override public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                                  List<Position> holdings, double cash) {
                return List.of();
            }
        };
        var config = new BacktestConfig(LocalDate.of(2025, 1, 2),
            LocalDate.of(2025, 1, 8), 1_000_000, "000905", 0);
        MarketDataAccess market = new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate date, Market m) {
                return new MarketSnapshot(date, Market.CN, Map.of("600001", 10.0),
                    Map.of(), Map.of(), 0, 0, 60, 0, 2, this, c -> List.of());
            }
            @Override public java.util.OptionalDouble closingPrice(String code, Market m,
                                                                   LocalDate date) {
                if (code.contains("000905") || code.equals("600001"))
                    return java.util.OptionalDouble.of(10.0);
                return java.util.OptionalDouble.empty();
            }
            @Override public java.util.OptionalDouble openPrice(String code, Market m,
                                                                LocalDate d) {
                return closingPrice(code, m, d);
            }
            @Override public java.util.OptionalDouble lastAvailablePrice(String code, Market m,
                                                                          LocalDate d, int n) {
                return closingPrice(code, m, d);
            }
            @Override public java.util.OptionalDouble benchmarkClose(String code, LocalDate d) {
                return java.util.OptionalDouble.of(5000.0);
            }
        };
        new BacktestEngine().runPipelined(config, provider, market,
            new BacktestPortfolio(config.initialCapital()), null);
        assertEquals(1, resets.get(), "BacktestEngine 每轮 runPipelined 开始应调用 provider.resetRunCaches");
    }

    // ── 6. 停牌 exact-day + fallback ──────────────────────────────

    @Test
    void suspensionUsesExactDayBarAndBrokerRejectsSuspended() throws Exception {
        LocalDate d1 = LocalDate.of(2025, 3, 7);
        LocalDate d2 = LocalDate.of(2025, 3, 10);
        String a = "600001";  // preloaded，有当日 bar
        String b = "600002";  // preloaded，当日无 bar（前日有）
        String c = "600003";  // 未预加载（不在 stocks.jsonl），当日无 bar（前日有）
        String d = "600004";  // 未预加载，有当日 bar
        for (String code : List.of(a, b, c, d)) {
            var list = new ArrayList<KLineBar>();
            list.add(new KLineStore.Bar(d1, new BigDecimal("10"), new BigDecimal("10"),
                new BigDecimal("10"), new BigDecimal("10"), 1_000_000L,
                new BigDecimal("10000000"), KLineStore.ADJUST_NONE));
            if (code.equals(a) || code.equals(d)) {
                list.add(new KLineStore.Bar(d2, new BigDecimal("10"), new BigDecimal("10"),
                    new BigDecimal("10"), new BigDecimal("10"), 1_000_000L,
                    new BigDecimal("10000000"), KLineStore.ADJUST_NONE));
            }
            kline.upsert(list, code, Market.CN, KLineStore.Period.DAILY,
                KLineStore.ADJUST_NONE);
            var fs = new ArrayList<AdjustmentFactorStore.Factor>();
            for (LocalDate dt : List.of(d1, d2)) {
                fs.add(new AdjustmentFactorStore.Factor(dt, BigDecimal.ONE));
            }
            factorStore.upsertFactors(code, Market.CN, fs);
        }
        writeStocks(a, "甲", b, "乙");
        var idx = new StockInfoIndex(null);
        var indexStore = new IndexKLineStore(db);
        var idxBars = new ArrayList<KLineBar>();
        for (LocalDate dt : List.of(d1, d2)) {
            idxBars.add(new IndexKLineStore.Bar(dt, new BigDecimal("5000"),
                new BigDecimal("5000"), new BigDecimal("5000"), new BigDecimal("5000"),
                1_000_000L));
        }
        indexStore.upsert("SH000905", idxBars);
        indexStore.upsert("SH000906", idxBars);
        var access = new KLineMarketDataAccess(kline, indexStore, idx, sector);
        var snap = access.snapshot(d2, Market.CN);
        assertFalse(snap.isSuspended(a), "有当日 bar 不应停牌");
        assertTrue(snap.isSuspended(b), "前日有收盘但当日无 bar 必须判停牌");
        assertTrue(snap.isSuspended(c), "未预加载 code 也走 fallback exact-day bar 判停牌");
        assertFalse(snap.isSuspended(d), "未预加载但当日有 bar 不应停牌");
        assertTrue(access.hasBarOn(a, Market.CN, d2));
        assertFalse(access.hasBarOn(b, Market.CN, d2));
        assertFalse(access.hasBarOn(c, Market.CN, d2));
        assertTrue(access.hasBarOn(d, Market.CN, d2));

        var broker = new DefaultBroker();
        assertTrue(broker.isBuyable(a, snap), "非停牌且未涨停应可买");
        assertFalse(broker.isBuyable(b, snap), "停牌股 broker 不得买入");
        assertFalse(broker.isBuyable(c, snap), "fallback 判定的停牌股 broker 不得买入");
        var posB = new Position(b, "乙", "momentum", 1000, 10.0,
            d1.minusDays(2), d1.minusDays(1), 10.0);
        assertFalse(broker.isSellable(posB, snap), "停牌股 broker 不得卖出");
    }
}
