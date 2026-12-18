package com.jujin.harness.strategy;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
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
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndustryHistoryStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.UniverseHistoryStore;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.policy.TradingStrategy;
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
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** B6 复审 P1/P2 独立回归：增量重锚、panel universe 指纹、taxonomy 缓存键、坏行跳过/失败抛错。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6ReviewRegressionTest {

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
    private CorporateEventStore events;
    private UniverseHistoryStore universe;
    private IndustryHistoryStore industry;
    private NewsCache news;
    private FundFlowCache flow;
    private SectorHeatService sector;

    @BeforeEach
    void setUp() throws Exception {
        for (String k : KEYS) oldProps.put(k, System.getProperty(k));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("factor.panel.enabled", "true");
        Files.createDirectories(DataLayout.cacheDir());
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("review.db") + "?busy_timeout=10000", "sa", ""));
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

    private FactorEngine engine(SectorHeatService sh) {
        return new FactorEngine(kline, fin, flow, news, sh, null, null);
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

    private static KLineBar bar(LocalDate d, double price) {
        BigDecimal p = BigDecimal.valueOf(price).setScale(4, RoundingMode.HALF_UP);
        return new KLineStore.Bar(d, p, p, p, p, 20_000_000L,
            new BigDecimal("200000000"), KLineStore.ADJUST_NONE);
    }

    private void seedStock(String code, List<LocalDate> dates, double start, double growth) {
        var bars = new ArrayList<KLineBar>();
        for (int i = 0; i < dates.size(); i++) {
            bars.add(bar(dates.get(i), start * Math.pow(growth, i)));
        }
        kline.upsert(bars, code, Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_NONE);
        var fs = new ArrayList<AdjustmentFactorStore.Factor>();
        for (LocalDate d : dates) fs.add(new AdjustmentFactorStore.Factor(d, BigDecimal.ONE));
        factorStore.upsertFactors(code, Market.CN, fs);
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

    // ── 1) ensurePanels 增量重锚 ─────────────────────────────────

    @Test
    void ensurePanelsIncrementalReanchorHandlesSuspensionExRightsAndNoBarGap() throws Exception {
        LocalDate t1 = LocalDate.of(2025, 3, 7);
        LocalDate t2 = LocalDate.of(2025, 3, 10);
        LocalDate t3 = LocalDate.of(2025, 3, 11);
        var oldDates = tradingDaysEnding(t1, 130);
        String a = "600001";
        String b = "600002";
        // 旧 bar raw=10 / factor=0.9；A 在 t3 除权 raw=9/factor=1.0；B gap 内无 bar 但除权。
        for (String code : List.of(a, b)) {
            var bars = new ArrayList<KLineBar>();
            var fs = new ArrayList<AdjustmentFactorStore.Factor>();
            for (LocalDate d : oldDates) {
                bars.add(bar(d, 10.0));
                fs.add(new AdjustmentFactorStore.Factor(d, new BigDecimal("0.9")));
            }
            kline.upsert(bars, code, Market.CN, KLineStore.Period.DAILY,
                KLineStore.ADJUST_NONE);
            fs.add(new AdjustmentFactorStore.Factor(t3, BigDecimal.ONE));
            factorStore.upsertFactors(code, Market.CN, fs);
            seedFund(code, 1.0, 5.0, 1000.0, 100.0);
        }
        kline.upsert(List.of(bar(t3, 9.0)), a, Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_NONE);
        writeStocks(a, "甲", b, "乙");
        universe.snapshot(t1, new LinkedHashMap<>(Map.of(a, "甲", b, "乙")));
        var idx = new StockInfoIndex(null, universe);
        var pipeline = new BatchFactorPipeline(kline, fin, engine(sector), idx, sector,
            null, industry);

        int built = pipeline.ensurePanels(List.of(t2, t3), 90, null);
        assertEquals(2, built, "t2/t3 两个缺失 panel 应各建一次");
        var store = FactorPanelStore.fromEnvironment();
        var p2 = store.load(t2, 90, idx.universeFingerprint(t2)).orElseThrow();
        var p3 = store.load(t3, 90, idx.universeFingerprint(t3)).orElseThrow();

        double aMom2 = p2.rows().get(a).factors().get(Factor.MOMENTUM);
        double aMom3 = p3.rows().get(a).factors().get(Factor.MOMENTUM);
        assertEquals(37.5, aMom2, 1e-6, "t2 常数复权序列 momentum 应为 37.5");
        assertEquals(aMom2, aMom3, 1e-6,
            "除权后 t3 必须与 t2 MOMENTUM 一致（无虚假跳空），实际 " + aMom3);
        assertNotEquals(25.0, aMom3, 1e-6, "旧重锚 bug 会把 t3 MOMENTUM 算成 25.0");

        // B 在 old window 有持仓、gap (t3) 无 bar 但期间因子 0.9→1.0：旧 bars 必须按因子重锚，
        // 保持 momentum 不变，同时 PE（价格 10→9）下降。
        assertTrue(p2.rows().containsKey(b), "t2 应有 B");
        assertTrue(p3.rows().containsKey(b), "gap 无 bar 的 B 也必须保留在 t3 panel");
        double bMom2 = p2.rows().get(b).factors().get(Factor.MOMENTUM);
        double bMom3 = p3.rows().get(b).factors().get(Factor.MOMENTUM);
        assertEquals(37.5, bMom2, 1e-6);
        assertEquals(bMom2, bMom3, 1e-6, "gap 无 bar 的旧 bars 也必须按因子重锚");
        double bPe2 = p2.rows().get(b).factors().get(Factor.PE);
        double bPe3 = p3.rows().get(b).factors().get(Factor.PE);
        assertTrue(bPe3 < bPe2, "因子重锚后 B 价格 10→9，PE 强度应下降: "
            + bPe2 + " -> " + bPe3);
    }

    // ── 2) panel universe/ST 指纹 + marker ───────────────────────

    @Test
    void panelUniverseAndStFingerprintRebuildsAndLegacyLoadMarkerCompatibility() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600001";
        String b = "600002";
        String c = "600003";
        seedStock(a, dates, 10.0, 1.002);
        seedStock(b, dates, 12.0, 1.001);
        seedStock(c, dates, 8.0, 1.000);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        seedFund(b, 1.5, 4.0, 800.0, 150.0);
        seedFund(c, 1.0, 3.0, 600.0, 100.0);
        writeStocks(a, "甲", b, "乙", c, "丙");
        var idx = new StockInfoIndex(null, universe);
        var pipeline = new BatchFactorPipeline(kline, fin, engine(sector), idx, sector,
            null, industry);
        var store = FactorPanelStore.fromEnvironment();

        // 无 universe_history：先生成 panel（当前索引 A,B,C）。
        var p0 = pipeline.ensurePanel(asOf, 90);
        assertNotNull(p0);
        assertEquals(Set.of(a, b, c), p0.rows().keySet());
        String fp0 = idx.universeFingerprint(asOf);
        assertTrue(store.exists(asOf, 90, fp0));
        assertTrue(store.load(asOf, 90, fp0).isPresent());

        // 写 asOf 的 universe_history：成员去掉 C，名字 A=甲/B=乙。
        universe.snapshot(LocalDate.of(2025, 3, 3),
            new LinkedHashMap<>(Map.of(a, "甲", b, "乙")));
        String fp1 = idx.universeFingerprint(asOf);
        assertNotEquals(fp0, fp1, "成员变化必须改变 universe 指纹");
        assertFalse(store.exists(asOf, 90, fp1), "新指纹不得命中旧 panel");
        assertTrue(store.load(asOf, 90, fp1).isEmpty(), "3 参 load 旧 universe 应 miss");
        var p1 = pipeline.ensurePanel(asOf, 90);
        assertNotNull(p1, "universe 变化后应重建 panel");
        assertEquals(Set.of(a, b), p1.rows().keySet(), "rows 应为新成员 A,B");
        assertTrue(store.load(asOf, 90, fp1).isPresent(), "重建后新指纹应命中");
        assertTrue(store.load(asOf, 90, fp0).isEmpty(), "旧指纹不得命中新 panel");
        String marker = Files.readString(
            store.file(asOf, 90).resolveSibling("2025-03-10.jsonl.gz.ok"),
            StandardCharsets.UTF_8);
        assertTrue(marker.contains("universe=" + fp1), "marker 应写 universe 指纹: " + marker);

        // 替换同一快照日期：A 变 ST；名称/ST 变化也必须 miss 并重建。
        universe.snapshot(LocalDate.of(2025, 3, 3),
            new LinkedHashMap<>(Map.of(a, "ST甲", b, "乙")));
        String fp2 = idx.universeFingerprint(asOf);
        assertNotEquals(fp1, fp2, "名称/ST 变化必须改变 universe 指纹");
        assertFalse(store.exists(asOf, 90, fp2));
        var p2 = pipeline.ensurePanel(asOf, 90);
        assertNotNull(p2);
        assertEquals(Set.of(a, b), p2.rows().keySet());
        assertTrue(p2.rows().get(a).st(), "重建 panel 行 A 应反映新 ST 状态: " + p2.rows().get(a));
        assertTrue(store.load(asOf, 90, fp2).isPresent());
        var scored = pipeline.computeAsOf(asOf, ScoringProfile.MOMENTUM);
        var codes = scored.stream().map(e -> e.getKey().code()).toList();
        assertFalse(codes.contains(a), "computeAsOf 应过滤新 ST A: " + codes);
        assertTrue(codes.contains(b), "非 ST B 应保留: " + codes);

        // 损坏 marker size：exists/load miss，load 清理文件；ensurePanel 重建成功。
        Path f = store.file(asOf, 90);
        Path ok = f.resolveSibling("2025-03-10.jsonl.gz.ok");
        String original = Files.readString(ok, StandardCharsets.UTF_8);
        Files.writeString(ok, original.replaceAll("(?m)^size=.*$", "size=1\n"),
            StandardCharsets.UTF_8);
        assertFalse(store.exists(asOf, 90, fp2), "size 不一致 marker 不得命中");
        assertTrue(store.load(asOf, 90, fp2).isEmpty(), "size 不一致 load 应 miss");
        assertFalse(Files.exists(f), "损坏 size load 应清理面板文件");
        var rebuiltSize = pipeline.ensurePanel(asOf, 90);
        assertNotNull(rebuiltSize);
        assertTrue(Files.isRegularFile(f), "ensurePanel 应重建面板文件");
        assertTrue(store.load(asOf, 90, fp2).isPresent());

        // 损坏 marker sha256：同样 miss + 重建。
        String markerNow = Files.readString(ok, StandardCharsets.UTF_8);
        Files.writeString(ok, markerNow.replaceAll("(?m)^sha256=.*$", "sha256=deadbeef"),
            StandardCharsets.UTF_8);
        assertFalse(store.exists(asOf, 90, fp2), "sha256 不一致 marker 不得命中");
        assertTrue(store.load(asOf, 90, fp2).isEmpty());
        assertFalse(Files.exists(f), "损坏 sha load 应清理文件");
        assertNotNull(pipeline.ensurePanel(asOf, 90));
        assertTrue(store.load(asOf, 90, fp2).isPresent());
    }

    // ── 3) score cache taxonomy/universe/lag 指纹 + 坏行 ─────────

    @Test
    void scoreCacheTaxonomyUniverseLagKeysAndCorruptLineHandling() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600001";
        String b = "600002";
        seedStock(a, dates, 10.0, 1.003);
        seedStock(b, dates, 12.0, 1.001);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        seedFund(b, 1.5, 4.0, 800.0, 150.0);
        writeStocks(a, "甲", b, "乙");
        universe.snapshot(LocalDate.of(2025, 3, 3),
            new LinkedHashMap<>(Map.of(a, "甲", b, "乙")));
        var idx = new StockInfoIndex(null, universe);

        var strat1 = new CaptureStrategy("aigu", 90);
        var sector1 = new SectorHeatService();
        var prov1 = new ScoringSignalProvider(strat1, idx, engine(sector1), kline, fin,
            sector1, null, null, null, null, Map.of(), industry);
        prov1.evaluate(asOf, snapshot(asOf), List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(strat1.ranked), "初始序列评分应含 A,B");
        Path cacheDir = DataLayout.outputsDir().resolve("score-cache");
        var files1 = cacheFiles(cacheDir);
        assertEquals(1, files1.size(), "首轮应写一个 score cache: " + files1);
        Path cacheFile = files1.get(0);
        var validLines = Files.readAllLines(cacheFile, StandardCharsets.UTF_8)
            .stream().filter(l -> !l.isBlank()).toList();
        assertEquals(2, validLines.size());
        String validCode = JsonUtils.parseObject(validLines.get(0)).getString("code");

        // 单行坏 JSON/坏类型：只跳过坏行，有效行仍返回（不重算）。
        Files.writeString(cacheFile, validLines.get(0) + "\n{broken-json\n"
            + "{\"code\":123,\"techScore\":\"oops\"}\n"
            + "{\"code\":\"600002\",\"techScore\":\"not-num\"}\n", StandardCharsets.UTF_8);
        var stratBad = new CaptureStrategy("aigu", 90);
        var provBad = new ScoringSignalProvider(stratBad, idx, engine(sector1), kline, fin,
            sector1, null, null, null, null, Map.of(), industry);
        assertDoesNotThrow(() -> provBad.evaluate(asOf, snapshot(asOf), List.of(), 1_000_000));
        assertEquals(Set.of(a, b), codes(stratBad.ranked),
            "任意坏行应使整文件失效并重算全量（不返回部分子集/不抛异常）");
        var rewrittenMixed = Files.readAllLines(cacheFile, StandardCharsets.UTF_8)
            .stream().filter(l -> !l.isBlank()).toList();
        assertEquals(2, rewrittenMixed.size(), "混合坏行重算后应写回完整缓存");

        // 全部坏行：返回空 -> 重算全部并写回有效缓存。
        Files.writeString(cacheFile, "{broken-json\n{\"code\":123}\n"
            + "{\"code\":\"600001\",\"techScore\":\"bad\"}\n", StandardCharsets.UTF_8);
        var stratAllBad = new CaptureStrategy("aigu", 90);
        var provAllBad = new ScoringSignalProvider(stratAllBad, idx, engine(sector1), kline, fin,
            sector1, null, null, null, null, Map.of(), industry);
        provAllBad.evaluate(asOf, snapshot(asOf), List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(stratAllBad.ranked), "全部坏行应触发重算全量");
        var rewritten = Files.readAllLines(cacheFile, StandardCharsets.UTF_8)
            .stream().filter(l -> !l.isBlank()).toList();
        assertEquals(2, rewritten.size());
        for (String line : rewritten) assertNotNull(JsonUtils.parseObject(line), line);
        Map<String, Double> scoresBefore = scoreMap(stratAllBad.ranked);

        // 分类历史变更：IndustryHistoryStore.record + stock_info_history/stock_info + 板块快照。
        industry.record(a, "新行业", asOf.minusDays(30));
        Path info = DataLayout.cacheDir().resolve("stock_info.jsonl");
        Path hist = DataLayout.cacheDir().resolve("stock_info_history.jsonl");
        Files.writeString(hist, "{\"code\":\"600001\",\"industry\":\"新行业\","
            + "\"conceptTags\":[\"新概念\"],\"effectiveFrom\":\"2025-02-01T00:00:00Z\"}\n",
            StandardCharsets.UTF_8);
        Files.writeString(info, "{\"code\":\"600001\",\"conceptTags\":[\"新概念\"]}\n",
            StandardCharsets.UTF_8);
        Path sectorDir = DataLayout.cacheDir().resolve("sectors");
        Files.createDirectories(sectorDir);
        Files.writeString(sectorDir.resolve("eastmoney_concept.jsonl"),
            "{\"date\":\"" + asOf + "\",\"snapshot\":[{\"name\":\"新概念\","
                + "\"changePct\":5.0,\"stockCount\":10}]}\n", StandardCharsets.UTF_8);

        var strat2 = new CaptureStrategy("aigu", 90);
        var sector2 = new SectorHeatService();
        var prov2 = new ScoringSignalProvider(strat2, idx, engine(sector2), kline, fin,
            sector2, null, null, null, null, Map.of(), industry);
        prov2.evaluate(asOf, snapshot(asOf), List.of(), 1_000_000);
        var files2 = cacheFiles(cacheDir);
        assertEquals(2, files2.size(), "分类历史变化应写新 cache 文件（不命中旧缓存）: " + files2);
        assertTrue(files2.contains(cacheFile));
        assertEquals(List.of("新概念"), sector2.getConceptTags(a, asOf));
        var scoreA = strat2.ranked.stream().filter(s -> s.code().equals(a)).findFirst().orElseThrow();
        assertEquals("新行业", scoreA.industry(), "结果应反映新 industry");
        assertNotEquals(scoresBefore.get(a), scoreA.compositeFor("aigu"), 1e-9,
            "概念/板块历史变化应反映到评分结果");
        assertEquals(Set.of(a, b), codes(strat2.ranked));

        // 名称/ST 更新（同一快照日期替换）：universe 指纹变化 → 新缓存，ST A 被过滤。
        universe.snapshot(LocalDate.of(2025, 3, 3),
            new LinkedHashMap<>(Map.of(a, "ST甲", b, "乙")));
        var strat3 = new CaptureStrategy("aigu", 90);
        var prov3 = new ScoringSignalProvider(strat3, idx, engine(sector2), kline, fin,
            sector2, null, null, null, null, Map.of(), industry);
        prov3.evaluate(asOf, snapshot(asOf), List.of(), 1_000_000);
        assertEquals(Set.of(b), codes(strat3.ranked),
            "名称/ST 更新后缓存应 miss，新结果排除 ST A");
        var files3 = cacheFiles(cacheDir);
        assertTrue(files3.size() > files2.size(), "名称/ST 更新后应生成新 cache 文件: " + files3);
        String u3 = idx.universeFingerprint(asOf);
        assertTrue(files3.stream().anyMatch(p -> p.getFileName().toString().contains("_u" + u3 + "_")),
            "新缓存名应含新 universe 指纹 " + u3 + ": " + files3);

        // publishLagDays 不同：不串缓存（新文件名含 _lag95_）。
        var stratLag = new CaptureStrategy("aigu", 95);
        var provLag = new ScoringSignalProvider(stratLag, idx, engine(sector2), kline, fin,
            sector2, null, null, null, null, Map.of(), industry);
        provLag.evaluate(asOf, snapshot(asOf), List.of(), 1_000_000);
        var files4 = cacheFiles(cacheDir);
        assertTrue(files4.size() > files3.size(),
            "publishLagDays 变化应写独立缓存文件而非命中旧 cache: " + files4);
        assertTrue(files4.stream().anyMatch(p -> p.getFileName().toString().contains("_lag95_")),
            "缓存文件名应区分 lag=95: " + files4);
        assertEquals(Set.of(b), codes(stratLag.ranked));
    }

    private static Set<String> codes(List<StockScore> ranked) {
        var out = new java.util.LinkedHashSet<String>();
        for (var s : ranked) out.add(s.code());
        return out;
    }

    private static Map<String, Double> scoreMap(List<StockScore> ranked) {
        var out = new LinkedHashMap<String, Double>();
        for (var s : ranked) out.put(s.code(), s.compositeFor("aigu"));
        return out;
    }

    private static List<Path> cacheFiles(Path root) throws Exception {
        if (!Files.isDirectory(root)) return List.of();
        try (var s = Files.list(root)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList();
        }
    }

    private static MarketSnapshot snapshot(LocalDate date) {
        return new MarketSnapshot(date, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 60, 0, 2, null, c -> List.of(), MarketSnapshot.PHASE_FULL);
    }

    private static final class CaptureStrategy implements TradingStrategy {
        private final String sid;
        private final int lag;
        List<StockScore> ranked = List.of();
        CaptureStrategy(String sid, int lag) { this.sid = sid; this.lag = lag; }
        @Override public String strategyId() { return sid; }
        @Override public int scoreRefreshInterval() { return 1; }
        @Override public int publishLagDays() { return lag; }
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

    // ── 4) P2：anchorFactors 失败抛错 + save 失败/revision 不匹配 ──

    @Test
    void anchorFactorsFailureThrowsAndPanelSaveFailureReturnsFalse() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        // anchorFactors DB 路径失败必须上抛（不静默空 Map）。
        Database badDb = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("closed.db") + "?busy_timeout=10000", "sa", ""));
        var closedKline = new KLineStore(badDb, new AdjustmentFactorStore(badDb));
        badDb.close();
        var ex = assertThrows(IllegalStateException.class,
            () -> closedKline.anchorFactors(Market.CN, asOf),
            "anchorFactors DB 构造/查询失败必须抛 IllegalStateException");
        assertNotNull(ex.getMessage());

        // FactorPanelStore.save revision 不匹配 / 写入失败 -> false。
        var row = new FactorPanel.Row("600001", Map.of(Factor.MOMENTUM, 50.0), true,
            false, false, true, true, true, 0.1);
        var store = new FactorPanelStore(dir.resolve("panel-rev"), "r1", true);
        var wrongRev = new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, asOf, "r2",
            Map.of("600001", row));
        assertFalse(store.save(wrongRev), "revision 不匹配 save 应返回 false");
        assertFalse(store.exists(asOf, 90, ""), "rejected save 不得落盘");

        Path rootAsFile = dir.resolve("panel-root-is-file");
        Files.writeString(rootAsFile, "not a directory", StandardCharsets.UTF_8);
        var failing = new FactorPanelStore(rootAsFile, "r1", true);
        var okPanel = new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, asOf, "r1",
            Map.of("600001", row));
        assertFalse(failing.save(okPanel), "写入失败 save 应返回 false（不抛异常）");
    }

    @Test
    void panelSaveFailureIsNotCountedBuiltByEnsurePanels() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600001";
        seedStock(a, dates, 10.0, 1.001);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        writeStocks(a, "甲");
        universe.snapshot(LocalDate.of(2025, 3, 3), new LinkedHashMap<>(Map.of(a, "甲")));
        // 让 panel root 路径成为普通文件，save 必然失败。
        Path outputs = DataLayout.outputsDir();
        Files.createDirectories(outputs);
        Files.writeString(outputs.resolve("factor-panel"), "blocked", StandardCharsets.UTF_8);
        var idx = new StockInfoIndex(null, universe);
        var pipeline = new BatchFactorPipeline(kline, fin, engine(sector), idx, sector,
            null, industry);
        int built = pipeline.ensurePanels(List.of(asOf), 90, null);
        assertEquals(0, built, "panel save 失败不得计入 built/新建成功");
        var store = FactorPanelStore.fromEnvironment();
        assertFalse(store.exists(asOf, 90, ""), "写入失败不应有 panel 命中");
    }
}
