package com.jujin.harness.strategy;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.DefaultCustomFactorScorer;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.kernel.FactorPanelRevision;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.db.BatchReadPool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5c-1 BatchScoreEngine.scoreAllCustom 新契约：PIT CustomFactorPanelStore + params 校验，
 * 不依赖 FactorRunService/latest 指针。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class BatchScoreEngineCustomPanelContractTest {

    private static final int N = 25;
    private static final LocalDate D1 = LocalDate.parse("2026-12-01");
    private static final LocalDate D2 = LocalDate.parse("2026-12-02");
    private static final String REF = "custom:fa@1";

    @TempDir
    Path dir;

    private Map<String, String> previous;
    private BatchReadPool pool;
    private BatchScoreEngine engine;
    private FactorDslRegistry registry;
    private CustomFactorPanelStore panels;
    private final DefaultCustomFactorScorer scorer = new DefaultCustomFactorScorer();

    private static String code(int i) { return String.format("%06d", 600001 + i); }

    @BeforeEach
    void setUp() throws Exception {
        previous = new LinkedHashMap<>();
        for (String key : List.of("harness.app.dir", "harness.data.dir", "harness.config.dir",
            "harness.runtime.dir", "harness.log.dir")) {
            previous.put(key, System.getProperty(key));
        }
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());

        Path cacheDir = DataLayout.cacheDir();
        Files.createDirectories(cacheDir);
        var stocks = new StringBuilder();
        for (int i = 0; i < N; i++) {
            stocks.append("{\"code\":\"").append(code(i))
                .append("\",\"name\":\"测试股票").append(i)
                .append("\",\"market\":\"CN\",\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");
        }
        Files.writeString(cacheDir.resolve("stocks.jsonl"), stocks.toString());

        Path dbFile = DataLayout.marketDb();
        Files.createDirectories(dbFile.getParent());
        var db = Database.create(PoolConfig.defaults(
            DataLayout.sqliteUrl(dbFile), "sa", ""));
        try {
            var factorStore = new AdjustmentFactorStore(db);
            var kline = new KLineStore(db, factorStore);
            new FundamentalsStore(db);
            var dates = new ArrayList<LocalDate>();
            LocalDate d = D2.minusDays(159);
            for (int i = 0; i < 160; i++) dates.add(d.plusDays(i));
            for (int i = 0; i < N; i++) {
                String c = code(i);
                var bars = new ArrayList<KLineBar>();
                var factors = new ArrayList<AdjustmentFactorStore.Factor>();
                double close = 10.0 + i * 0.5;
                for (int j = 0; j < dates.size(); j++) {
                    LocalDate date = dates.get(j);
                    close = close * (1.0 + 0.001 * (i + 1));
                    BigDecimal p = BigDecimal.valueOf(close).setScale(4, RoundingMode.HALF_UP);
                    long vol = 5_000_000L;
                    BigDecimal amount = p.multiply(BigDecimal.valueOf(vol))
                        .setScale(2, RoundingMode.HALF_UP);
                    bars.add(new KLineStore.Bar(date, p, p, p, p, vol, amount,
                        KLineStore.ADJUST_NONE));
                    factors.add(new AdjustmentFactorStore.Factor(date, BigDecimal.ONE));
                }
                kline.upsert(bars, c, Market.CN, KLineStore.Period.DAILY,
                    KLineStore.ADJUST_NONE);
                factorStore.upsertFactors(c, Market.CN, factors);
            }
        } finally {
            db.close();
        }

        pool = new BatchReadPool();
        var kline = pool.klineStore();
        var fin = pool.fundamentalsStore();
        var news = new NewsCache();
        var flow = new FundFlowCache();
        var sector = new SectorHeatService();
        var factorEngine = new FactorEngine(kline, fin, flow, news, sector, null);
        var index = new StockInfoIndex(null);
        assertEquals(N, index.allCnCodes().size());
        engine = new BatchScoreEngine(index, factorEngine, pool, null, sector);

        registry = new FactorDslRegistry(DataLayout.factorsDir());
        assertTrue(registry.createDraft("fa", "fa", "",
            "factor fa { params: { w: int = 2 [1, 10]; } value: ts_mean(return_1d, $w); }",
            List.of(), "u").ok());
        assertTrue(registry.markValidated("fa", 1, "v").ok());
        assertTrue(registry.createDraft("fb", "fb", "", "factor fb { value: volume; }",
            List.of(), "u").ok());
        assertTrue(registry.markValidated("fb", 1, "v").ok());
        panels = new CustomFactorPanelStore(
            DataLayout.factorsDir().resolve("values/panels"), registry,
            () -> FactorPanelRevision.current(DataLayout.runtimeDir()));
    }

    @AfterEach
    void tearDown() {
        if (pool != null) pool.close();
        if (previous != null) {
            for (var e : previous.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    private static Map<String, Double> scores(
            com.jujin.harness.factor.score.CustomScoreBatch batch) {
        var m = new LinkedHashMap<String, Double>();
        for (var s : batch.scores()) m.put(s.code(), s.score());
        return m;
    }

    private com.jujin.harness.factor.score.CustomScoreBatch run(
            CustomScoringProfile profile, Map<String, ?> params, LocalDate asOf) {
        return engine.scoreAllCustom(0, profile, scorer, panels, params, asOf, () -> false);
    }

    @Test
    void paramsSelectPanelAndFlatEqualsPerRef() {
        var profile = new CustomScoringProfile("pfa", "pfa", Map.of(REF, 1.0));
        var valuesW2 = new LinkedHashMap<String, Double>();
        var valuesW5 = new LinkedHashMap<String, Double>();
        for (int i = 0; i < N; i++) {
            valuesW2.put(code(i), 20.0 + i);       // 20..44
            valuesW5.put(code(i), 80.0 - i);       // 80..56
        }
        panels.write(panels.key(REF, Map.of("w", 2), "CN"), D1.toString(), valuesW2);
        panels.write(panels.key(REF, Map.of("w", 5), "CN"), D1.toString(), valuesW5);

        var b2 = run(profile, Map.of("w", 2), D1);
        var s2 = scores(b2);
        assertEquals(N, s2.size());
        assertEquals(20.0, s2.get(code(0)), 1e-9, "w=2 应读 w=2 面板");
        assertEquals(44.0, s2.get(code(24)), 1e-9);
        assertTrue(b2.scanned() >= N);

        var b5 = run(profile, Map.of("w", 5), D1);
        var s5 = scores(b5);
        assertEquals(80.0, s5.get(code(0)), 1e-9, "w=5 应读 w=5 面板");
        assertEquals(56.0, s5.get(code(24)), 1e-9);
        assertNotEquals(s2, s5);

        var perRef = run(profile, Map.of(REF, Map.of("w", 2)), D1);
        assertEquals(s2, scores(perRef), "扁平 {w:2} 与 per-ref 应读同一面板");
    }

    @Test
    void pitOnlyReadsAsOfPanelAndMissingIsPartial() {
        var profile = new CustomScoringProfile("pfa", "pfa", Map.of(REF, 1.0));
        var d1Values = new LinkedHashMap<String, Double>();
        for (int i = 0; i < N; i++) d1Values.put(code(i), 20.0 + i);
        panels.write(panels.key(REF, Map.of("w", 2), "CN"), D1.toString(), d1Values);
        // D2 仅 code0 有值；其余 code 缺失，且不得回退读 D1。
        panels.write(panels.key(REF, Map.of("w", 2), "CN"), D2.toString(),
            Map.of(code(0), 99.0));

        var d2 = run(profile, Map.of("w", 2), D2);
        var byCode = new LinkedHashMap<String, com.jujin.harness.factor.score.CustomStockScore>();
        for (var s : d2.scores()) byCode.put(s.code(), s);
        assertEquals(N, d2.scores().size());
        var c0 = byCode.get(code(0));
        assertNotNull(c0);
        assertEquals(99.0, c0.score(), 1e-9, "D2 有值 code 用 D2 值");
        assertEquals(1.0, c0.coverage(), 1e-9);
        assertTrue(c0.missing().isEmpty());

        var c1 = byCode.get(code(1));
        assertNotNull(c1);
        assertTrue(c1.coverage() < 1.0, "D2 缺失 ref 值 coverage 必须 <1: " + c1);
        assertTrue(c1.missing().contains(REF), "missing 应含 " + REF + ": " + c1.missing());
        assertEquals(50.0, c1.score(), 1e-9,
            "D2 缺面板时不得泄漏 D1 值（中性 50，而非 D1 的 21）");

        // 整日无面板时全部缺失，同样不得读 D1。
        var d3 = D2.plusDays(1);
        var b3 = run(profile, Map.of("w", 2), d3);
        assertFalse(b3.scores().isEmpty());
        for (var s : b3.scores()) {
            assertTrue(s.coverage() < 1.0);
            assertTrue(s.missing().contains(REF));
            assertEquals(50.0, s.score(), 1e-9);
        }
    }

    @Test
    void mixedRefsPerRefParamsHitBothPanelsAndFlatIsRejected() {
        var mixed = new CustomScoringProfile("pmix", "pmix",
            Map.of("custom:fa@1", 0.5, "custom:fb@1", 0.5));
        var faValues = new LinkedHashMap<String, Double>();
        var fbValues = new LinkedHashMap<String, Double>();
        for (int i = 0; i < N; i++) {
            faValues.put(code(i), 60.0 + i);       // 60..84
            fbValues.put(code(i), 80.0 - i * 0.5); // 80..68
        }
        panels.write(panels.key("custom:fa@1", Map.of("w", 2), "CN"), D1.toString(), faValues);
        panels.write(panels.key("custom:fb@1", Map.of(), "CN"), D1.toString(), fbValues);

        var goodParams = Map.<String, Object>of(
            "custom:fa@1", Map.of("w", 2),
            "custom:fb@1", Map.of());
        var batch = run(mixed, goodParams, D1);
        var sc = scores(batch);
        assertEquals(N, sc.size(), "per-ref 应同时命中两块面板: " + batch);
        // code0: 50 + 0.5*(60-50) + 0.5*(80-50) = 70
        assertEquals(70.0, sc.get(code(0)), 1e-9);
        // code24: 50 + 0.5*(84-50) + 0.5*(68-50) = 76
        assertEquals(76.0, sc.get(code(24)), 1e-9);
        for (var s : batch.scores()) {
            assertEquals(1.0, s.coverage(), 1e-9);
            assertTrue(s.missing().isEmpty());
        }

        var flat = assertThrows(IllegalArgumentException.class,
            () -> run(mixed, Map.of("w", 2), D1),
            "混合有参/无参画像扁平 {w:2} 必须 IAE 而不是静默空结果");
        assertTrue(flat.getMessage().contains("custom:fb@1"), flat.getMessage());
        assertTrue(flat.getMessage().contains("未知参数"), flat.getMessage());

        var badUnknown = assertThrows(IllegalArgumentException.class,
            () -> run(mixed, Map.of("custom:fa@1", Map.of("zzz", 1),
                "custom:fb@1", Map.of()), D1));
        assertTrue(badUnknown.getMessage().contains("未知参数"), badUnknown.getMessage());
        var badRange = assertThrows(IllegalArgumentException.class,
            () -> run(mixed, Map.of("custom:fa@1", Map.of("w", 999),
                "custom:fb@1", Map.of()), D1));
        assertTrue(badRange.getMessage().contains("超出范围"), badRange.getMessage());
        var badInt = assertThrows(IllegalArgumentException.class,
            () -> run(mixed, Map.of("custom:fa@1", Map.of("w", 2.5),
                "custom:fb@1", Map.of()), D1));
        assertTrue(badInt.getMessage().contains("必须是整数"), badInt.getMessage());
        var badType = assertThrows(IllegalArgumentException.class,
            () -> run(mixed, Map.of("custom:fa@1", Map.of("w", "2"),
                "custom:fb@1", Map.of()), D1));
        assertTrue(badType.getMessage().contains("参数类型不兼容"), badType.getMessage());
    }

    @Test
    void nullsAndNoCustomParamsValidation() {
        var pfa = new CustomScoringProfile("pfa", "pfa", Map.of(REF, 1.0));
        var builtin = new CustomScoringProfile("builtin", "builtin", Map.of("momentum", 1.0));

        assertThrows(IllegalArgumentException.class, () ->
            engine.scoreAllCustom(0, null, scorer, panels, Map.of("w", 2), D1, () -> false));
        assertThrows(IllegalArgumentException.class, () ->
            engine.scoreAllCustom(0, pfa, null, panels, Map.of("w", 2), D1, () -> false));
        assertThrows(IllegalArgumentException.class, () ->
            engine.scoreAllCustom(0, pfa, scorer, null, Map.of("w", 2), D1, () -> false),
            "有 custom refs 但 panels=null 必须拒绝");

        var noCustom = assertThrows(IllegalArgumentException.class, () ->
            engine.scoreAllCustom(0, builtin, scorer, panels, Map.of("k", 1), D1, () -> false),
            "无 custom refs + 非空 params 必须拒绝");
        assertTrue(noCustom.getMessage().contains("无 custom"), noCustom.getMessage());

        // 无 custom refs + 空 params 正常（不依赖面板）。
        var b = engine.scoreAllCustom(0, builtin, scorer, null, Map.of(), D1, () -> false);
        assertNotNull(b);
        assertNotNull(b.scores());
    }

    @Test
    void asOfNullAndFutureRejectedWithoutReadingFuturePanel() {
        var profile = new CustomScoringProfile("pfa", "pfa", Map.of(REF, 1.0));
        var nullAsOf = assertThrows(IllegalArgumentException.class, () ->
            engine.scoreAllCustom(0, profile, scorer, panels, Map.of("w", 2), null,
                () -> false));
        assertTrue(nullAsOf.getMessage().contains("asOf"), nullAsOf.getMessage());

        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var futurePanels = new CustomFactorPanelStore(
            DataLayout.factorsDir().resolve("values/panels-future"), registry,
            () -> FactorPanelRevision.current(DataLayout.runtimeDir())) {
            @Override
            public Map<String, Double> read(PanelKey key, String date) {
                reads.incrementAndGet();
                return super.read(key, date);
            }
        };
        LocalDate future = LocalDate.parse("2099-01-01");
        futurePanels.write(futurePanels.key(REF, Map.of("w", 2), "CN"),
            future.toString(), Map.of(code(0), 88.0));
        var futureEx = assertThrows(IllegalArgumentException.class, () ->
            engine.scoreAllCustom(0, profile, scorer, futurePanels, Map.of("w", 2), future,
                () -> false));
        assertTrue(futureEx.getMessage().contains("asOf")
                || futureEx.getMessage().contains("晚于今天"), futureEx.getMessage());
        assertEquals(0, reads.get(), "未来日期必须拒绝且不得读取未来面板");

        var noPanels = assertThrows(IllegalArgumentException.class, () ->
            engine.scoreAllCustom(0, profile, scorer, null, Map.of("w", 2), D1,
                () -> false));
        assertTrue(noPanels.getMessage().contains("panels")
                || noPanels.getMessage().contains("面板"), noPanels.getMessage());
    }
}
