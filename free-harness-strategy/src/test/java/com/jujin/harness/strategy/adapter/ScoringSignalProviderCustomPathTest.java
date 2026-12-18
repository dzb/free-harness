package com.jujin.harness.strategy.adapter;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.factor.score.CustomBacktestScoreService;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.DefaultCustomFactorScorer;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.policy.TradingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5b-2 ScoringSignalProvider custom 端到端契约：withCustomScoring 返回新模式、保留开关、
 * warmPanels=0；真实 SQLite/KLine/FactorEngine 下 PIT、partial 排除与 custom 缓存隔离。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ScoringSignalProviderCustomPathTest {

    private static final LocalDate D1 = LocalDate.parse("2026-12-01");
    private static final LocalDate D2 = LocalDate.parse("2026-12-02");
    private static final List<String> CODES = List.of("600519", "000001", "300750");

    @TempDir
    Path dir;

    private Map<String, String> previous;
    private Path defaultCustomCache;
    private Map<String, Long> defaultCacheSnapshot;

    @BeforeEach
    void sandbox() throws Exception {
        defaultCustomCache = DataLayout.outputsDir().resolve("score-cache").resolve("custom");
        defaultCacheSnapshot = snapshotDir(defaultCustomCache);
        previous = new LinkedHashMap<>();
        for (String key : List.of("harness.app.dir", "harness.data.dir", "harness.config.dir",
            "harness.runtime.dir", "harness.log.dir", "freeway.db.url",
            "freeway.db.username", "freeway.db.password")) {
            previous.put(key, System.getProperty(key));
        }
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("market.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
    }

    @AfterEach
    void restore() {
        if (previous == null) return;
        for (var e : previous.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static final class CaptureStrategy implements TradingStrategy {
        List<StockScore> ranked = List.of();

        @Override public String strategyId() { return "momentum"; }
        @Override public int scoreRefreshInterval() { return 1; }
        @Override public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                              List<Position> holdings, double availableCash,
                                              List<StockScore> todayRanked) {
            ranked = List.copyOf(todayRanked);
            return List.of();
        }
        @Override public double score(StockFactors factors) { return 50.0; }
    }

    private static Object field(Object target, String name) throws Exception {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private CustomFactorPanelStore panels(FactorDslRegistry registry) {
        return new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
    }

    @Test
    void withCustomScoringReturnsCustomProviderAndPreservesFlags() throws Exception {
        var strategy = new CaptureStrategy();
        var base = new ScoringSignalProvider(strategy, null, null, null, null, null);
        base.withCounterStrikeBuyBack(false);
        base.withWeeklyTrendConfirm(false);
        base.withHeldDailyScoring(false);
        var profile = new CustomScoringProfile("p", "p", Map.of("momentum", 1.0));
        var scorer = new DefaultCustomFactorScorer();
        var panelStore = new CustomFactorPanelStore(dir.resolve("panels"), null, () -> "r1");

        var badBuiltin = assertThrows(IllegalArgumentException.class, () ->
            base.withCustomScoring(profile, scorer, panelStore, Map.of("k", 1)),
            "builtin-only profile + 非空 params 必须拒绝");
        assertTrue(badBuiltin.getMessage().contains("无 custom"), badBuiltin.getMessage());

        var custom = base.withCustomScoring(profile, scorer, panelStore, Map.of());
        assertNotNull(custom);
        assertNotSame(base, custom, "withCustomScoring 应返回新 provider");
        assertSame(profile, field(custom, "customProfile"));
        assertSame(scorer, field(custom, "customScorer"));
        assertSame(panelStore, field(custom, "customPanels"));
        assertEquals(Boolean.FALSE, field(custom, "counterStrikeBuyBack"));
        assertEquals(Boolean.FALSE, field(custom, "weeklyTrendConfirm"));
        assertEquals(Boolean.FALSE, field(custom, "heldDailyScoring"));
        assertEquals(0, custom.warmPanels(D1, D2), "custom 模式 warmPanels 必须返回 0");

        var defaultProvider = new ScoringSignalProvider(strategy, null, null, null, null, null)
            .withCustomScoring(profile, scorer, panelStore, Map.of());
        assertEquals(Boolean.TRUE, field(defaultProvider, "counterStrikeBuyBack"));
        assertEquals(Boolean.TRUE, field(defaultProvider, "weeklyTrendConfirm"));
        assertEquals(Boolean.TRUE, field(defaultProvider, "heldDailyScoring"));
    }

    @Test
    void directProviderAndServiceRejectInvalidParamsInsteadOfEmptyResults() {
        var registry = new FactorDslRegistry(dir.resolve("reg-direct"));
        assertTrue(registry.createDraft("fa", "fa", "",
            "factor fa { params: { w: int = 3 [1, 10]; } value: ts_mean(close, $w); }",
            List.of(), "u").ok());
        assertTrue(registry.markValidated("fa", 1, "v").ok());
        assertTrue(registry.createDraft("fb", "fb", "", "factor fb { value: volume; }",
            List.of(), "u").ok());
        assertTrue(registry.markValidated("fb", 1, "v").ok());
        var panels = new CustomFactorPanelStore(dir.resolve("panels-direct"), registry,
            () -> "r1");
        var scorer = new DefaultCustomFactorScorer();
        var base = new ScoringSignalProvider(new CaptureStrategy(), null, null, null, null, null);
        var mixed = new CustomScoringProfile("pmix", "pmix",
            Map.of("custom:fa@1", 0.5, "custom:fb@1", 0.5));

        var flat = assertThrows(IllegalArgumentException.class, () ->
            base.withCustomScoring(mixed, scorer, panels, Map.of("w", 10)),
            "混合有参/无参画像 + 扁平 params 直连 provider 必须 IAE");
        assertTrue(flat.getMessage().contains("custom:fb@1"), flat.getMessage());
        assertTrue(flat.getMessage().contains("未知参数"), flat.getMessage());

        var valid = base.withCustomScoring(mixed, scorer, panels, Map.of(
            "custom:fb@1", Map.of(), "custom:fa@1", Map.of("w", 10)));
        assertNotNull(valid, "合法 per-ref params 应可构造 provider");
        assertEquals(0, valid.warmPanels(D1, D2));

        var unknownParam = assertThrows(IllegalArgumentException.class, () ->
            base.withCustomScoring(mixed, scorer, panels, Map.of(
                "custom:fa@1", Map.of("zzz", 1), "custom:fb@1", Map.of())));
        assertTrue(unknownParam.getMessage().contains("未知参数"), unknownParam.getMessage());
        var badType = assertThrows(IllegalArgumentException.class, () ->
            base.withCustomScoring(mixed, scorer, panels, Map.of(
                "custom:fa@1", Map.of("w", "10"), "custom:fb@1", Map.of())));
        assertTrue(badType.getMessage().contains("参数类型不兼容"), badType.getMessage());
        var outOfRange = assertThrows(IllegalArgumentException.class, () ->
            base.withCustomScoring(mixed, scorer, panels, Map.of(
                "custom:fa@1", Map.of("w", 999), "custom:fb@1", Map.of())));
        assertTrue(outOfRange.getMessage().contains("超出范围"), outOfRange.getMessage());
        var unknownRef = assertThrows(IllegalArgumentException.class, () ->
            base.withCustomScoring(mixed, scorer, panels,
                Map.of("custom:zz@1", Map.of())));
        assertTrue(unknownRef.getMessage().contains("custom:zz@1"), unknownRef.getMessage());

        var serviceFlat = assertThrows(IllegalArgumentException.class,
            () -> CustomBacktestScoreService.paramsByRef(mixed, registry,
                Map.of("w", 10)));
        assertTrue(serviceFlat.getMessage().contains("custom:fb@1"), serviceFlat.getMessage());
        assertEquals(Map.of("custom:fa@1", Map.of("w", 10), "custom:fb@1", Map.of()),
            CustomBacktestScoreService.paramsByRef(mixed, registry, Map.of(
                "custom:fb@1", Map.of(), "custom:fa@1", Map.of("w", 10))));

        assertThrows(IllegalArgumentException.class, () ->
            CustomBacktestScoreService.scoreAsOf(
                new CustomBacktestScoreService.BacktestScoreRequest(D1, mixed,
                    List.of("c1"), "CN", Map.of("w", 10), 0),
                (code, asOf) -> new StockFactors(
                    new java.util.EnumMap<>(com.jujin.harness.strategy.Factor.class)),
                scorer, panels),
            "scoreAsOf 直连对混合画像 + 扁平非法 params 必须 IAE");
    }

    private static MarketSnapshot snapshot(LocalDate date) {
        return new MarketSnapshot(date, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 50, 0, 1, null, c -> List.of());
    }

    private static Map<String, Double> scores(List<StockScore> ranked) {
        return ranked.stream().collect(java.util.stream.Collectors.toMap(
            StockScore::code, s -> s.compositeFor("momentum"),
            (a, b) -> a, LinkedHashMap::new));
    }

    @Test
    void customPathIsPitPartialSafeAndCacheIsolated() throws Exception {
        Path expectedCacheRoot = DataLayout.outputsDir().resolve("score-cache");

        Path cacheDir = DataLayout.cacheDir();
        Files.createDirectories(cacheDir);
        var stockLines = new StringBuilder();
        stockLines.append("{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\"}\n");
        stockLines.append("{\"code\":\"000001\",\"name\":\"平安银行\",\"market\":\"CN\"}\n");
        stockLines.append("{\"code\":\"300750\",\"name\":\"宁德时代\",\"market\":\"CN\"}\n");
        Files.writeString(cacheDir.resolve("stocks.jsonl"), stockLines.toString());

        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("market.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var factorStore = new AdjustmentFactorStore(db);
            var kline = new KLineStore(db, factorStore);
            var fin = new FundamentalsStore(db);
            for (int ci = 0; ci < CODES.size(); ci++) {
                String code = CODES.get(ci);
                var bars = new ArrayList<KLineStore.Bar>();
                var factors = new ArrayList<AdjustmentFactorStore.Factor>();
                LocalDate start = D2.minusDays(159);
                for (int i = 0; i < 160; i++) {
                    double close = 10.0 + ci * 5.0 + i * 0.05;
                    long volume = 5_000_000L;
                    var price = BigDecimal.valueOf(close);
                    bars.add(new KLineStore.Bar(start.plusDays(i), price, price, price, price,
                        volume, BigDecimal.valueOf(close * volume)));
                    factors.add(new AdjustmentFactorStore.Factor(start.plusDays(i),
                        BigDecimal.ONE));
                }
                // raw + factor PIT 数据（NONE bars + 每日 factor=1.0），query(...,QFQ,date) 可重锚
                assertTrue(kline.upsert(bars, code, Market.CN, KLineStore.Period.DAILY,
                    KLineStore.ADJUST_NONE) > 0);
                factorStore.upsertFactors(code, Market.CN, factors);
            }

            var news = new NewsCache(cacheDir);
            var flow = new FundFlowCache(cacheDir);
            var sector = new SectorHeatService();
            var engine = new FactorEngine(kline, fin, flow, news, sector, null);
            var index = new StockInfoIndex(null);

            var registry = new FactorDslRegistry(dir.resolve("registry"));
            assertTrue(registry.createDraft("fa", "fa", "",
                "factor fa { params: { w: int = 3 [1, 10]; } value: ts_mean(close, $w); }",
                List.of(), "u").ok());
            assertTrue(registry.markValidated("fa", 1, "v").ok());
            assertTrue(registry.createDraft("fb", "fb", "", "factor fb { value: volume; }",
                List.of(), "u").ok());
            assertTrue(registry.markValidated("fb", 1, "v").ok());
            assertTrue(registry.createDraft("fc", "fc", "",
                "factor fc { params: { w: int = 3 [1, 10]; } value: ts_mean(close, $w); }",
                List.of(), "u").ok());
            assertTrue(registry.markValidated("fc", 1, "v").ok());
            var panels = panels(registry);
            var ka = panels.key("custom:fa@1", Map.of(), "CN");
            panels.write(ka, "2026-12-01",
                Map.of("600519", 80.0, "000001", 70.0));
            panels.write(ka, "2026-12-02",
                Map.of("600519", 20.0, "000001", 30.0));
            var kb = panels.key("custom:fb@1", Map.of(), "CN");
            panels.write(kb, "2026-12-01",
                Map.of("600519", 30.0, "000001", 60.0));

            var scorer = new DefaultCustomFactorScorer();
            var profileA = new CustomScoringProfile("pa", "pa", Map.of("custom:fa@1", 1.0));
            var strategyA = new CaptureStrategy();
            var providerA = new ScoringSignalProvider(strategyA, index, engine, kline, fin, sector)
                .withCustomScoring(profileA, scorer, panels, Map.of());

            providerA.evaluate(D1, snapshot(D1), List.of(), 1_000_000);
            var d1 = scores(strategyA.ranked);
            assertEquals(Set.of("600519", "000001"), d1.keySet(),
                "partial 缺 300750 面板值不得进入 ranked: " + strategyA.ranked);
            assertEquals(80.0, d1.get("600519"), 1e-9, "D1 只用 D1 面板值");
            assertEquals(70.0, d1.get("000001"), 1e-9);
            assertEquals("600519", strategyA.ranked.get(0).code(), "按综合分降序");

            providerA.evaluate(D2, snapshot(D2), List.of(), 1_000_000);
            var d2 = scores(strategyA.ranked);
            assertEquals(20.0, d2.get("600519"), 1e-9, "D2 换日换值，不得读 D1");
            assertEquals(30.0, d2.get("000001"), 1e-9);
            assertFalse(d2.containsKey("300750"), "300750 始终缺面板值");

            Path customCache = expectedCacheRoot.resolve("custom");
            assertTrue(Files.isDirectory(customCache),
                "应在 outputs/score-cache/custom/ 生成缓存: " + customCache);
            int c1 = countJsonl(customCache);
            assertTrue(c1 > 0, "D1/D2 应生成 custom 缓存文件");
            try (var files = Files.list(customCache)) {
                var names = files.filter(p -> p.getFileName().toString().endsWith(".jsonl"))
                    .map(p -> p.getFileName().toString()).toList();
                assertFalse(names.isEmpty());
                for (String name : names) {
                    assertTrue(name.matches("v\\d+_[0-9a-f]{64}\\.jsonl"),
                        "custom 缓存文件名应为 v<SCORE_CACHE_VERSION>_<sha256>.jsonl: " + name);
                }
            }

            // 不同 profile 权重不共享旧缓存。
            var profileB = new CustomScoringProfile("pb", "pb",
                Map.of("custom:fa@1", 0.5, "custom:fb@1", 0.5));
            var strategyB = new CaptureStrategy();
            var providerB = new ScoringSignalProvider(strategyB, index, engine, kline, fin, sector)
                .withCustomScoring(profileB, scorer, panels, Map.of());
            providerB.evaluate(D1, snapshot(D1), List.of(), 1_000_000);
            var b = scores(strategyB.ranked);
            assertEquals(55.0, b.get("600519"), 1e-9);
            assertEquals(65.0, b.get("000001"), 1e-9);
            int c2 = countJsonl(customCache);
            assertTrue(c2 > c1, "不同 profile 权重必须生成独立缓存文件");

            // params 透传：{w:10} 面板必须由同 params provider 读取，空 params 不得命中它。
            var params = Map.<String, Object>of("w", 10);
            var kParams = panels.key("custom:fa@1", params, "CN");
            panels.write(kParams, "2026-12-01", Map.of("600519", 45.0, "000001", 55.0));
            panels.write(kParams, "2026-12-02", Map.of("600519", 25.0, "000001", 35.0));
            var strategyP = new CaptureStrategy();
            var providerP = new ScoringSignalProvider(strategyP, index, engine, kline, fin, sector)
                .withCustomScoring(profileA, scorer, panels, params);
            providerP.evaluate(D1, snapshot(D1), List.of(), 1_000_000);
            var p1 = scores(strategyP.ranked);
            assertEquals(Set.of("600519", "000001"), p1.keySet(),
                "params 面板 partial 仍不得进入: " + strategyP.ranked);
            assertEquals(45.0, p1.get("600519"), 1e-9, "params={w:10} 应读取同参面板");
            assertEquals(55.0, p1.get("000001"), 1e-9);
            providerP.evaluate(D2, snapshot(D2), List.of(), 1_000_000);
            var p2 = scores(strategyP.ranked);
            assertEquals(25.0, p2.get("600519"), 1e-9, "params 面板也必须 PIT 换日换值");
            assertEquals(35.0, p2.get("000001"), 1e-9);
            int c3 = countJsonl(customCache);
            assertTrue(c3 > c2, "params 不同必须产生独立缓存文件/panel key");

            var strategyEmpty = new CaptureStrategy();
            var providerEmpty = new ScoringSignalProvider(strategyEmpty, index, engine, kline, fin, sector)
                .withCustomScoring(profileA, scorer, panels, Map.of());
            providerEmpty.evaluate(D1, snapshot(D1), List.of(), 1_000_000);
            var emptyParamsScores = scores(strategyEmpty.ranked);
            assertEquals(80.0, emptyParamsScores.get("600519"), 1e-9,
                "空 params 仍读空 params 面板，不得串读 {w:10}");
            assertEquals(70.0, emptyParamsScores.get("000001"), 1e-9);
            assertEquals(c3, countJsonl(customCache),
                "空 params 命中既有缓存，不应新增或串用 params 缓存");

            // 混合画像 fa(无参)+fb(无参默认) 的 per-ref 场景：这里用 fb（无参）+fc（带参）。
            var kcParam = panels.key("custom:fc@1", Map.of("w", 10), "CN");
            panels.write(kcParam, "2026-12-01", Map.of("600519", 40.0, "000001", 50.0));
            var profileMixed = new CustomScoringProfile("pmix", "pmix",
                Map.of("custom:fb@1", 0.5, "custom:fc@1", 0.5));
            var mixedParams = new LinkedHashMap<String, Object>();
            mixedParams.put("custom:fb@1", Map.of());
            mixedParams.put("custom:fc@1", Map.of("w", 10));
            var strategyMixed = new CaptureStrategy();
            var providerMixed = new ScoringSignalProvider(strategyMixed, index, engine, kline, fin,
                sector).withCustomScoring(profileMixed, scorer, panels, mixedParams);
            providerMixed.evaluate(D1, snapshot(D1), List.of(), 1_000_000);
            var mixed = scores(strategyMixed.ranked);
            assertEquals(Set.of("600519", "000001"), mixed.keySet(),
                "per-ref params 必须同时命中两块面板: " + strategyMixed.ranked);
            assertEquals(35.0, mixed.get("600519"), 1e-9);
            assertEquals(55.0, mixed.get("000001"), 1e-9);
            assertEquals("000001", strategyMixed.ranked.get(0).code());
            assertFalse(mixed.containsKey("300750"));

            // 扁平 {}：fb 默认面板命中，但 fc 的带参面板缺失 → partial 排除，结果为空。
            var strategyFlatEmpty = new CaptureStrategy();
            var providerFlatEmpty = new ScoringSignalProvider(strategyFlatEmpty, index, engine,
                kline, fin, sector).withCustomScoring(profileMixed, scorer, panels, Map.of());
            providerFlatEmpty.evaluate(D1, snapshot(D1), List.of(), 1_000_000);
            assertTrue(strategyFlatEmpty.ranked.isEmpty(),
                "扁平 {} 缺 fc 带参面板时所有 code partial，应无 ranked: "
                    + strategyFlatEmpty.ranked);

            // 不同 ref 版本不共享旧缓存。
            assertTrue(registry.delete("fa", 1).ok());
            assertTrue(registry.createDraft("fa", "fa", "", "factor fa { value: volume; }",
                List.of(), "u").ok());
            assertTrue(registry.markValidated("fa", 2, "v").ok());
            var ka2 = panels.key("custom:fa@2", Map.of(), "CN");
            panels.write(ka2, "2026-12-01",
                Map.of("600519", 60.0, "000001", 50.0));
            var profileC = new CustomScoringProfile("pc", "pc", Map.of("custom:fa@2", 1.0));
            var strategyC = new CaptureStrategy();
            var providerC = new ScoringSignalProvider(strategyC, index, engine, kline, fin, sector)
                .withCustomScoring(profileC, scorer, panels, Map.of());
            providerC.evaluate(D1, snapshot(D1), List.of(), 1_000_000);
            var c = scores(strategyC.ranked);
            assertEquals(60.0, c.get("600519"), 1e-9);
            assertEquals(50.0, c.get("000001"), 1e-9);
            assertTrue(countJsonl(customCache) > c3,
                "不同 ref 版本必须生成独立缓存文件");
            assertEquals(defaultCacheSnapshot, snapshotDir(defaultCustomCache),
                "evaluate 不得写入/修改默认 outputs/score-cache/custom");
        } finally {
            db.close();
        }
    }

    @Test
    void customCacheFileVersionAndCleanup() throws Exception {
        Path customDir = DataLayout.outputsDir().resolve("score-cache").resolve("custom");
        Files.createDirectories(customDir);
        var versionField = ScoringSignalProvider.class.getDeclaredField("SCORE_CACHE_VERSION");
        versionField.setAccessible(true);
        String currentVersion = (String) versionField.get(null);

        Path current = customDir.resolve(currentVersion + "_" + "a".repeat(64) + ".jsonl");
        Path oldVersion = customDir.resolve("v0_" + "b".repeat(64) + ".jsonl");
        Path noVersion = customDir.resolve("c".repeat(64) + ".jsonl");
        Path keepOther = customDir.resolve("keep.txt");
        Files.writeString(current, "{}\n");
        Files.writeString(oldVersion, "{}\n");
        Files.writeString(noVersion, "{}\n");
        Files.writeString(keepOther, "keep\n");

        int deleted = ScoringSignalProvider.cleanupStaleScoreCaches();
        assertTrue(deleted >= 2, "应删除旧版本/无版本 custom 缓存: deleted=" + deleted);
        assertTrue(Files.exists(current), "当前版本 custom 缓存必须保留: " + current);
        assertFalse(Files.exists(oldVersion), "旧版本 custom 缓存必须删除: " + oldVersion);
        assertFalse(Files.exists(noVersion), "无版本前缀 custom 缓存必须删除: " + noVersion);
        assertTrue(Files.exists(keepOther), "非 jsonl 文件不应被清理");
    }

    private static Map<String, Long> snapshotDir(Path dir) throws Exception {
        var out = new LinkedHashMap<String, Long>();
        if (!Files.isDirectory(dir)) return out;
        try (var files = Files.walk(dir)) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                out.put(dir.relativize(p).toString(),
                    Files.size(p) * 31 + Files.getLastModifiedTime(p).toMillis());
            }
        }
        return out;
    }

    private static int countJsonl(Path dir) throws Exception {
        if (!Files.isDirectory(dir)) return 0;
        try (var files = Files.list(dir)) {
            return (int) files.filter(p -> p.getFileName().toString().endsWith(".jsonl")).count();
        }
    }
}
