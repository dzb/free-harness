package com.jujin.harness.strategy;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.engine.KLineCacheManager;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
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
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.UniverseHistoryStore;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.aigu.AiguEngine;
import com.jujin.harness.strategy.aigu.AiguPolicy;
import com.jujin.harness.strategy.aigu.AiguTradeParams;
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
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** B6 剩余 P2 缓存/PIT 独立回归（strategy 侧）。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6P2PitCacheRegressionTest {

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
            "jdbc:sqlite:" + dir.resolve("p2-strategy.db") + "?busy_timeout=10000", "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        kline = new KLineStore(db, factorStore);
        fin = new FundamentalsStore(db);
        universe = new UniverseHistoryStore(db);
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

    private static List<LocalDate> tradingDaysEnding(LocalDate asOf, int n) {
        var out = new ArrayList<LocalDate>();
        var d = asOf;
        while (out.size() < n) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(0, d);
            d = d.minusDays(1);
        }
        return out;
    }

    private static List<LocalDate> tradingDaysStarting(LocalDate from, int n) {
        var out = new ArrayList<LocalDate>();
        var d = from;
        while (out.size() < n) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(d);
            d = d.plusDays(1);
        }
        return out;
    }

    private static MarketSnapshot snapshot(LocalDate date, Map<String, Double> prices) {
        return new MarketSnapshot(date, Market.CN, prices, Map.of(), Map.of(),
            0, 0, 80, 0, 2, null, c -> List.of(), MarketSnapshot.PHASE_FULL);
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

    private void seedFund(String code, double eps, double bps, double revenue, double profit) {
        fin.upsert(code, List.of(new FundamentalsClient.FinIndicator(
            "2024-12-31", "2025-02-01", "年报",
            revenue, 10.0, profit, 10.0, 40.0, 20.0, 15.0, 10.0,
            eps, bps, 30.0, 2.0, 2.0, 1_000_000_000.0, 500_000_000.0)));
    }

    private void writeStocks(String... pairs) throws Exception {
        Files.createDirectories(DataLayout.cacheDir());
        var sb = new StringBuilder();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            sb.append("{\"code\":\"").append(pairs[i]).append("\",\"name\":\"")
                .append(pairs[i + 1]).append("\",\"market\":\"CN\",\"exchange\":\"SSE\",")
                .append("\"board\":\"MAIN\",\"area\":\"\"}\n");
        }
        Files.writeString(DataLayout.cacheDir().resolve("stocks.jsonl"), sb.toString());
    }

    private FactorEngine engine(SectorHeatService sector) {
        return new FactorEngine(kline, fin, flow, news, sector, null, null);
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

    private static Set<String> codes(List<StockScore> ranked) {
        var out = new LinkedHashSet<String>();
        for (var s : ranked) out.add(s.code());
        return out;
    }

    private static List<Path> cacheFiles() throws Exception {
        Path root = DataLayout.outputsDir().resolve("score-cache");
        if (!Files.isDirectory(root)) return List.of();
        try (var s = Files.list(root)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList();
        }
    }

    // ── 新股前 5 交易日无涨跌停，第 6 日恢复 ────────────────────

    @Test
    void newListingSkipsPriceLimitsFirstFiveTradingDaysThenRestoresOnSixth() throws Exception {
        LocalDate start = LocalDate.of(2025, 3, 3);
        while (!TradingCalendar.isTradingDay(start, Market.CN)) start = start.plusDays(1);
        var days = tradingDaysStarting(start, 6);
        String code = "600001";
        writeStocks(code, "新股");
        var bars = new ArrayList<KLineBar>();
        for (LocalDate d : days) {
            BigDecimal p = new BigDecimal("10.0000");
            bars.add(new KLineStore.Bar(d, p, p, p, p, 1_000_000L,
                new BigDecimal("10000000"), KLineStore.ADJUST_NONE));
        }
        kline.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        // 市场覆盖起点早于新股首笔：用于区分“真新股”与“截断历史老股”
        LocalDate oldDay = days.get(0).minusDays(10);
        BigDecimal op = new BigDecimal("10.0000");
        kline.upsert(List.of(new KLineStore.Bar(oldDay, op, op, op, op, 1_000_000L,
            new BigDecimal("10000000"), KLineStore.ADJUST_NONE)), "600002", Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        KLineCacheManager.clear();
        var access = new KLineMarketDataAccess(kline, new IndexKLineStore(db),
            new StockInfoIndex(null), new SectorHeatService());
        for (int i = 0; i < 6; i++) {
            assertFalse(access.isNewListing(code, Market.CN, days.get(i)),
                "无真实上市日数据源：新股豁免保守关闭 (day " + (i + 1) + ")");
        }

        var broker = DefaultBroker.standard();
        var pos = new Position(code, "新股", "x", 100, 10.0, days.get(0), days.get(0), 10.0);
        // 第 2 日起按主板 ±10% 正常限幅（13 涨停不可买、7 跌停不可卖）
        for (int i = 1; i < 5; i++) {
            LocalDate d = days.get(i);
            var snap = new MarketSnapshot(d, Market.CN, Map.of(code, 13.0), Map.of(),
                Map.of(code, false), 0, 0, 50, 0, 1, access, c -> List.of(),
                MarketSnapshot.PHASE_FULL);
            assertFalse(broker.isBuyableAt(code, 13.0, snap),
                "+30% 应受限（day " + (i + 1) + "）");
            var sellSnap = new MarketSnapshot(d, Market.CN, Map.of(code, 7.0), Map.of(),
                Map.of(code, false), 0, 0, 50, 0, 1, access, c -> List.of(),
                MarketSnapshot.PHASE_FULL);
            assertFalse(broker.isSellableAt(pos, 7.0, sellSnap),
                "-30% 应受限（day " + (i + 1) + "）");
        }
        LocalDate d6 = days.get(5);
        var snap6 = new MarketSnapshot(d6, Market.CN, Map.of(code, 13.0), Map.of(),
            Map.of(code, false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        assertFalse(broker.isBuyableAt(code, 13.0, snap6),
            "第 6 日恢复 10% 涨停限制（前收 10，13 不可买）");
        var snap6Below = new MarketSnapshot(d6, Market.CN, Map.of(code, 10.9), Map.of(),
            Map.of(code, false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        assertTrue(broker.isBuyableAt(code, 10.9, snap6Below), "第 6 日 +9% 可买");
        var sellSnap6 = new MarketSnapshot(d6, Market.CN, Map.of(code, 7.0), Map.of(),
            Map.of(code, false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        assertFalse(broker.isSellableAt(pos, 7.0, sellSnap6),
            "第 6 日恢复 10% 跌停限制（前收 10，7 不可卖）");
    }

    // ── 目录内容摘要（同 size+恢复 mtime）触发 score cache miss ──

    @Test
    void directorySignatureContentDigestChangesOnSameSizeRestoredMtimeAndMissesCache()
            throws Exception {
        LocalDate asOf = LocalDate.of(2025, 4, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600001";
        String b = "600002";
        seedRawStock(a, dates, 10.0, 1.003, 1.0);
        seedRawStock(b, dates, 12.0, 1.001, 1.0);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        seedFund(b, 1.5, 4.0, 800.0, 150.0);
        writeStocks(a, "甲", b, "乙");
        universe.snapshot(asOf.minusDays(5), new LinkedHashMap<>(Map.of(a, "甲", b, "乙")));

        Files.createDirectories(news.directory());
        Files.createDirectories(flow.directory());
        Path newsFile = news.directory().resolve(a + ".jsonl");
        String line1 = "{\"date\":\"2025-04-01\",\"title\":\"公告\",\"text\":\"日常经营\"}\n";
        String line2 = "{\"date\":\"2025-04-01\",\"title\":\"公告\",\"text\":\"正常经营\"}\n";
        assertEquals(line1.getBytes(StandardCharsets.UTF_8).length,
            line2.getBytes(StandardCharsets.UTF_8).length, "测试行字节长度必须相同");
        Files.writeString(newsFile, line1, StandardCharsets.UTF_8);
        long size = Files.size(newsFile);
        FileTime mtime = Files.getLastModifiedTime(newsFile);
        String mtimeStr = mtime.toInstant().toString();
        String digest1 = FactorEngine.contentDigest(newsFile, size, mtimeStr);

        var idx = new StockInfoIndex(null, universe);
        var sector0 = new SectorHeatService();
        var strat0 = new CaptureStrategy("aigu");
        new ScoringSignalProvider(strat0, idx, engine(sector0), kline, fin, sector0, null,
            null, null, null, Map.of(), null)
            .evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 12.0)), List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(strat0.ranked));
        assertEquals(1, cacheFiles().size(), "基线应写 1 个 score cache");

        Thread.sleep(15);
        Files.writeString(newsFile, line2, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(newsFile, mtime);
        assertEquals(size, Files.size(newsFile), "覆盖后 size 应保持不变");
        assertEquals(mtime, Files.getLastModifiedTime(newsFile), "覆盖后 mtime 应恢复一致");
        String digest2 = FactorEngine.contentDigest(newsFile, size, mtimeStr);
        assertNotEquals(digest1, digest2,
            "同 size + 恢复 mtime 覆盖（仅 ctime 变化）必须改变内容摘要");

        var sector1 = new SectorHeatService();
        var strat1 = new CaptureStrategy("aigu");
        new ScoringSignalProvider(strat1, idx, engine(sector1), kline, fin, sector1, null,
            null, null, null, Map.of(), null)
            .evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 12.0)), List.of(), 1_000_000);
        assertEquals(2, cacheFiles().size(),
            "内容摘要变化必须触发 score cache miss 并生成新缓存文件");
        assertEquals(Set.of(a, b), codes(strat1.ranked));
    }

    // ── provider 注入自身 sectorHeatService 的 taxonomy 指纹 ────

    @Test
    void providerTaxonomyUsesOwnSectorHeatServiceEvenWhenEngineSectorIsMissing() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 4, 10);
        Path history = DataLayout.cacheDir().resolve("stock_info_history.jsonl");
        Files.writeString(history,
            "{\"code\":\"600001\",\"effectiveFrom\":\"2024-01-01\",\"conceptTags\":[\"板块A\"]}\n",
            StandardCharsets.UTF_8);
        // engine 未注入 SectorHeatService；taxonomy 只能来自 provider 自身的实例。
        var engineNoSector = new FactorEngine(kline, fin, flow, news, null, null, null);
        var provider1 = new ScoringSignalProvider(new CaptureStrategy("aigu"),
            new StockInfoIndex(null), engineNoSector, kline, fin, new SectorHeatService(), null,
            null, null, null, Map.of(), null);
        Method tax = ScoringSignalProvider.class.getDeclaredMethod("taxonomyFingerprint",
            LocalDate.class);
        tax.setAccessible(true);
        String fp1 = (String) tax.invoke(provider1, asOf);

        Files.writeString(history,
            "{\"code\":\"600001\",\"effectiveFrom\":\"2024-01-01\",\"conceptTags\":[\"板块B\"]}\n"
                + "{\"code\":\"600002\",\"effectiveFrom\":\"2024-02-01\",\"conceptTags\":[\"板块C\"]}\n",
            StandardCharsets.UTF_8);
        var provider2 = new ScoringSignalProvider(new CaptureStrategy("aigu"),
            new StockInfoIndex(null), engineNoSector, kline, fin, new SectorHeatService(), null,
            null, null, null, Map.of(), null);
        String fp2 = (String) tax.invoke(provider2, asOf);
        assertNotEquals(fp1, fp2,
            "provider.taxonomyFingerprint 必须包含自身 sectorHeatService.taxonomyFingerprint（引擎无 sector）");
    }

    // ── loadScoreCache 混合坏行整文件重算，全好诊断字段保留 ────

    @Test
    void mixedCorruptScoreCacheTriggersWholeFileRecomputeAndAllGoodKeepsDiagnostics()
            throws Exception {
        LocalDate asOf = LocalDate.of(2025, 4, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600011";
        String b = "600012";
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
        var files = cacheFiles();
        assertEquals(1, files.size());
        Path cacheFile = files.get(0);

        var complete = new StockScore("600099", "完整股", "行业全",
            11, 22, 33, 44, 55, 66, 77, 88, 99, 101, 102,
            Map.of(Factor.PE, 12.5, Factor.PB, 1.8),
            Map.of("aigu", 0.9), Map.of("aigu", List.of("ROADMAP")),
            Map.of("aigu", Map.of("MOMENTUM", 10.5)));
        String completeLine = JsonUtils.toJson(complete.toJson());
        String minimalValid = "{\"code\":\"600098\",\"techScore\":1,\"fundamentalScore\":2,"
            + "\"sentimentScore\":3,\"flowScore\":4,\"valueScore\":5,\"momentumScore\":6,"
            + "\"garpScore\":7,\"valuationScore\":8,\"aiguScore\":9}";

        // 1 好（完整行）+ 坏 JSON + 缺字段 + 非有限数 → 整文件失效重算，写回 2 行有效。
        String missingField = "{\"code\":\"600097\",\"techScore\":1,\"fundamentalScore\":2}";
        String nonFinite = completeLine.replaceFirst("\"aiguScore\"\\s*:\\s*[0-9.]+",
            "\"aiguScore\":\"Infinity\"");
        Files.writeString(cacheFile, completeLine + "\n{bad-json\n" + missingField + "\n"
            + nonFinite + "\n", StandardCharsets.UTF_8);
        var stratMixed = new CaptureStrategy("aigu");
        new ScoringSignalProvider(stratMixed, idx, eng, kline, fin, sector, null,
            null, null, null, Map.of(), null)
            .evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 12.0)), List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(stratMixed.ranked),
            "混合坏行不得只返回有效子集，必须整文件重算全量");
        var rewritten = Files.readAllLines(cacheFile, StandardCharsets.UTF_8).stream()
            .filter(l -> !l.isBlank()).toList();
        assertEquals(2, rewritten.size(), "重算应写回 2 行有效结果");
        for (String line : rewritten) {
            var o = JsonUtils.parseObject(line);
            assertNotNull(o);
            for (String core : List.of("techScore", "fundamentalScore", "sentimentScore",
                    "flowScore", "valueScore", "momentumScore", "garpScore",
                    "valuationScore", "aiguScore")) {
                assertTrue(o.get(core) instanceof Number, "重算行缺核心字段 " + core);
            }
        }

        // 全好缓存：命中并保留完整诊断字段。
        Files.writeString(cacheFile, completeLine + "\n" + minimalValid + "\n",
            StandardCharsets.UTF_8);
        var stratGood = new CaptureStrategy("aigu");
        new ScoringSignalProvider(stratGood, idx, eng, kline, fin, sector, null,
            null, null, null, Map.of(), null)
            .evaluate(asOf, snapshot(asOf, Map.of(a, 10.0, b, 12.0)), List.of(), 1_000_000);
        var byCode = new LinkedHashMap<String, StockScore>();
        for (var s : stratGood.ranked) byCode.put(s.code(), s);
        assertEquals(Set.of("600099", "600098"), byCode.keySet());
        var kept = byCode.get("600099");
        assertEquals("完整股", kept.name());
        assertEquals("行业全", kept.industry());
        assertEquals(102, kept.entryTimingScore(), 1e-9);
        assertEquals(99, kept.roadmapStage(), 1e-9);
        assertEquals(12.5, kept.valuationFactors().get(Factor.PE), 1e-9);
        assertEquals(0.9, kept.scoreCoverage().get("aigu"), 1e-9);
        assertEquals(List.of("ROADMAP"), kept.missingFactors().get("aigu"));
        assertEquals(10.5, kept.factorContributions().get("aigu").get("MOMENTUM"), 1e-9);
    }

    // ── FactorPanelStore 2 参 API 删除；3 参 universe 校验 ────────

    @Test
    void panelStoreTwoArgApiRemovedAndThreeArgUniverseValidationWorks() {
        assertThrows(NoSuchMethodException.class, () ->
            FactorPanelStore.class.getMethod("exists", LocalDate.class, int.class),
            "2 参 exists 必须在编译 API 层面删除");
        assertThrows(NoSuchMethodException.class, () ->
            FactorPanelStore.class.getMethod("load", LocalDate.class, int.class),
            "2 参 load 必须在编译 API 层面删除");

        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var row = new FactorPanel.Row("600001", Map.of(Factor.MOMENTUM, 50.0), true,
            false, false, true, true, true, 0.1);
        // legacy 5 参 panel：universe 指纹为空串，用 expected="" 校验可用。
        Path rootLegacy = dir.resolve("panel-legacy");
        var legacyStore = new FactorPanelStore(rootLegacy, "r1", true);
        var legacyPanel = new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, asOf, "r1",
            Map.of("600001", row));
        assertEquals("", legacyPanel.universeFingerprint());
        assertTrue(legacyStore.save(legacyPanel));
        assertTrue(legacyStore.exists(asOf, 90, ""));
        assertTrue(legacyStore.exists(asOf, 90, null), "expected=null 跳过 universe 校验");
        var legacyLoaded = legacyStore.load(asOf, 90, "").orElseThrow();
        assertEquals("r1", legacyLoaded.dataRevision());
        assertEquals("", legacyLoaded.universeFingerprint());
        assertFalse(legacyStore.exists(asOf, 90, "universe-x"));
        assertTrue(legacyStore.load(asOf, 90, "universe-x").isEmpty());

        // 显式 universe 指纹：必须与 marker 完全一致。
        Path rootU = dir.resolve("panel-universe");
        var uStore = new FactorPanelStore(rootU, "r1", true);
        var uPanel = new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, asOf, "r1",
            Map.of("600001", row), "u1");
        assertTrue(uStore.save(uPanel));
        assertTrue(uStore.exists(asOf, 90, "u1"));
        assertTrue(uStore.load(asOf, 90, "u1").isPresent());
        assertEquals("u1", uStore.load(asOf, 90, "u1").orElseThrow().universeFingerprint());
        assertFalse(uStore.exists(asOf, 90, "u2"), "universe 指纹不一致必须 miss");
        assertTrue(uStore.load(asOf, 90, "u2").isEmpty());
        assertFalse(uStore.exists(asOf, 90, ""), "显式 universe 面板不得被空指纹命中");
    }

    // ── KLineMarketDataAccess.safeQuery / AiguEngine.barsThrough 上抛 FactorCoverage ──

    @Test
    void factorCoverageExceptionPropagatesInMarketAccessAndAiguBarsThrough() {
        LocalDate d = LocalDate.of(2025, 5, 6);
        String code = "600021";
        BigDecimal p = new BigDecimal("10.0000");
        // 有 raw bar 但完全无复权因子 → query(QFQ, asOf) 抛 FactorCoverageException。
        kline.upsert(List.of(new KLineStore.Bar(d, p, p, p, p, 1_000_000L,
                new BigDecimal("10000000"), KLineStore.ADJUST_NONE)),
            code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        KLineCacheManager.clear();
        var access = new KLineMarketDataAccess(kline, null, null, null);
        assertThrows(KLineStore.FactorCoverageException.class,
            () -> access.isTrapDay(code, Market.CN, d),
            "KLineMarketDataAccess.safeQuery 遇因子覆盖不足必须上抛，不得吞成空/默认 false");

        var engine = new AiguEngine(AiguPolicy.production(AiguTradeParams.defaults()),
            null, kline);
        var ranked = List.of(new StockScore(code, "甲", "",
            50, 50, 50, 50, 50, 50, 50, 50, 50, 50, 50, Map.of()));
        var snap = snapshot(d, Map.of(code, 10.0));
        assertThrows(KLineStore.FactorCoverageException.class,
            () -> engine.evaluate(d, snap, List.of(), 1_000_000, ranked),
            "AiguEngine.barsThrough 遇因子覆盖不足必须上抛，不得跳过该股");
    }
}
