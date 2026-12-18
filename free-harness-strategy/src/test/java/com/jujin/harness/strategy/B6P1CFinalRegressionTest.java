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
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** B6 最终复审 P1-C 独立回归：瞬时分输入指纹、存量 QFQ/HFQ PIT 拒绝、revision 竞态、缺字段坏行。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6P1CFinalRegressionTest {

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
        System.setProperty("factor.panel.enabled", "true");
        Files.createDirectories(DataLayout.cacheDir());
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("final.db") + "?busy_timeout=10000", "sa", ""));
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

    private void seedStock(String code, List<LocalDate> dates, double start, double growth) {
        var bars = new ArrayList<KLineBar>();
        for (int i = 0; i < dates.size(); i++) {
            double c = start * Math.pow(growth, i);
            BigDecimal p = BigDecimal.valueOf(c).setScale(4, RoundingMode.HALF_UP);
            bars.add(new KLineStore.Bar(dates.get(i), p, p, p, p, 20_000_000L,
                new BigDecimal("200000000"), KLineStore.ADJUST_NONE));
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

    private static MarketSnapshot snapshot(LocalDate date) {
        return new MarketSnapshot(date, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 60, 0, 2, null, c -> List.of(), MarketSnapshot.PHASE_FULL);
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

    private FactorEngine engine(SectorHeatService sh) {
        return new FactorEngine(kline, fin, flow, news, sh, null, null);
    }

    private ScoringSignalProvider provider(CaptureStrategy strat, StockInfoIndex idx,
                                           SectorHeatService sh) {
        return new ScoringSignalProvider(strat, idx, engine(sh), kline, fin, sh,
            null, null, null, null, Map.of(), industry);
    }

    private static List<Path> cacheFiles() throws Exception {
        Path root = DataLayout.outputsDir().resolve("score-cache");
        if (!Files.isDirectory(root)) return List.of();
        try (var s = Files.list(root)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList();
        }
    }

    private static double scoreOf(List<StockScore> ranked, String code) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst()
            .orElseThrow().compositeFor("aigu");
    }

    // ── 1) sectors/news/fundflow 任一变化都必须使 score cache miss ──

    @Test
    void scoreCacheMissesOnSectorNewsFundFlowInputChangesAndHitsWhenUnchanged() throws Exception {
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
        industry.record(a, "行业甲", asOf.minusDays(30));

        // classification 文件（在整个用例中保持不变）。
        Path info = DataLayout.cacheDir().resolve("stock_info.jsonl");
        Path hist = DataLayout.cacheDir().resolve("stock_info_history.jsonl");
        Files.writeString(hist, "{\"code\":\"" + a + "\",\"industry\":\"行业甲\","
            + "\"conceptTags\":[\"板块X\"],\"effectiveFrom\":\"2024-01-01T00:00:00Z\"}\n",
            StandardCharsets.UTF_8);
        Files.writeString(info, "{\"code\":\"" + a + "\",\"conceptTags\":[\"板块X\"]}\n",
            StandardCharsets.UTF_8);
        Path sectorDir = DataLayout.cacheDir().resolve("sectors");
        Files.createDirectories(sectorDir);
        Path sectorFile = sectorDir.resolve("eastmoney_concept.jsonl");
        Files.writeString(sectorFile, sectorLine(asOf, 5.0), StandardCharsets.UTF_8);

        // 注入目录的 news/fundflow 文件（同步写，确保 size/mtime 可见）。
        Path newsFile = news.directory().resolve(a + ".jsonl");
        Path flowFile = flow.directory().resolve(a + ".jsonl");
        Files.writeString(newsFile,
            "{\"date\":\"2025-03-01\",\"title\":\"公告\",\"text\":\"日常经营\"}\n",
            StandardCharsets.UTF_8);
        Files.writeString(flowFile,
            "{\"date\":\"2025-03-01\",\"content\":\"主力流入\"}\n", StandardCharsets.UTF_8);

        var idx = new StockInfoIndex(null, universe);
        var sector0 = new SectorHeatService();
        assertEquals(0.05, sector0.getStockSectorHeatValue(a, asOf).orElse(Double.NaN), 1e-9,
            "前置：sector +5% 应匹配 A 的概念板块");
        var strat0 = new CaptureStrategy("aigu");
        provider(strat0, idx, sector0).evaluate(asOf, snapshot(asOf), List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(strat0.ranked));
        double baseA = scoreOf(strat0.ranked, a);
        var files0 = cacheFiles();
        assertEquals(1, files0.size(), "首轮写一个 score cache: " + files0);
        Path baseFile = files0.get(0);
        FileTime baseMtime = Files.getLastModifiedTime(baseFile);
        long baseSize = Files.size(baseFile);

        // 未改动：新 provider 必须命中旧 cache（不重写文件、结果一致）。
        Thread.sleep(25);
        var sectorSame = new SectorHeatService();
        var stratSame = new CaptureStrategy("aigu");
        provider(stratSame, idx, sectorSame).evaluate(asOf, snapshot(asOf), List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(stratSame.ranked));
        assertEquals(baseA, scoreOf(stratSame.ranked, a), 1e-9, "未改动结果应一致");
        assertEquals(1, cacheFiles().size(), "未改动不得新增 cache 文件");
        assertEquals(baseMtime, Files.getLastModifiedTime(baseFile), "未改动应命中旧 cache 不重写");
        assertEquals(baseSize, Files.size(baseFile));

        // 仅修改 sectors 文件内容：changePct +5 -> -5；classification 文件不变。
        Thread.sleep(20);
        Files.writeString(sectorFile, sectorLine(asOf, -5.0), StandardCharsets.UTF_8);
        var sector1 = new SectorHeatService();
        assertEquals(-0.05, sector1.getStockSectorHeatValue(a, asOf).orElse(Double.NaN), 1e-9);
        var stratSector = new CaptureStrategy("aigu");
        provider(stratSector, idx, sector1).evaluate(asOf, snapshot(asOf), List.of(), 1_000_000);
        var files1 = cacheFiles();
        assertEquals(2, files1.size(), "sectors 变化必须 miss 并写新 cache: " + files1);
        double sectorA = scoreOf(stratSector.ranked, a);
        assertNotEquals(baseA, sectorA, 1e-9, "仅改 sector changePct 应得到不同评分");

        // 仅修改 news 文件一行：中性 -> 利好。
        Thread.sleep(20);
        Files.writeString(newsFile,
            "{\"date\":\"2025-03-01\",\"title\":\"重大利好订单增长\",\"text\":\"业绩增长盈利改善\"}\n",
            StandardCharsets.UTF_8);
        var stratNews = new CaptureStrategy("aigu");
        provider(stratNews, idx, new SectorHeatService()).evaluate(asOf, snapshot(asOf),
            List.of(), 1_000_000);
        var files2 = cacheFiles();
        assertEquals(3, files2.size(), "news 文件变化必须 miss 并写新 cache: " + files2);
        double newsA = scoreOf(stratNews.ranked, a);
        assertNotEquals(sectorA, newsA, 1e-9, "仅改 news 内容应得到不同评分");

        // 仅修改 fundflow 文件一行：主力流入 -> 主力流出（不同长度保证 size 变化）。
        Thread.sleep(20);
        Files.writeString(flowFile,
            "{\"date\":\"2025-03-01\",\"content\":\"主力流出明显\"}\n", StandardCharsets.UTF_8);
        var stratFlow = new CaptureStrategy("aigu");
        provider(stratFlow, idx, new SectorHeatService()).evaluate(asOf, snapshot(asOf),
            List.of(), 1_000_000);
        var files3 = cacheFiles();
        assertEquals(4, files3.size(), "fundflow 文件变化必须 miss 并写新 cache: " + files3);
        double flowA = scoreOf(stratFlow.ranked, a);
        assertNotEquals(newsA, flowA, 1e-9, "仅改 fundflow 内容应得到不同评分");

        // 修改后再无改动：应命中新 cache，不再新增文件。
        var stratFinal = new CaptureStrategy("aigu");
        provider(stratFinal, idx, new SectorHeatService()).evaluate(asOf, snapshot(asOf),
            List.of(), 1_000_000);
        assertEquals(4, cacheFiles().size(), "未再改动应命中最新 cache 不新增文件");
        assertEquals(flowA, scoreOf(stratFinal.ranked, a), 1e-9);
    }

    private static String sectorLine(LocalDate date, double changePct) {
        return "{\"date\":\"" + date + "\",\"snapshot\":[{\"name\":\"板块X\","
            + "\"changePct\":" + changePct + ",\"stockCount\":10}]}\n";
    }

    private static Set<String> codes(List<StockScore> ranked) {
        var out = new LinkedHashSet<String>();
        for (var s : ranked) out.add(s.code());
        return out;
    }

    // ── 2) KLineStore 存量 QFQ/HFQ + adjustAsOf 显式抛异常 ──────

    @Test
    void storedQfqHfqBarsRejectAdjustAsOfButLegacyNullStillReturns() {
        LocalDate d1 = LocalDate.of(2025, 1, 2);
        LocalDate d2 = LocalDate.of(2025, 1, 3);
        LocalDate d3 = LocalDate.of(2025, 1, 6);
        for (String adjust : List.of(KLineStore.ADJUST_QFQ, KLineStore.ADJUST_HFQ)) {
            String code = adjust.equals(KLineStore.ADJUST_QFQ) ? "600011" : "600012";
            var bars = new ArrayList<KLineBar>();
            for (LocalDate d : List.of(d1, d2, d3)) {
                bars.add(new KLineStore.Bar(d, new BigDecimal("10"), new BigDecimal("10"),
                    new BigDecimal("10"), new BigDecimal("10"), 100_000L,
                    new BigDecimal("1000000"), adjust));
            }
            kline.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, adjust);

            // 查询范围越过 asOf：必须显式抛异常，不返回 t>asOf / 不假装 PIT 重锚。
            var exFuture = assertThrows(KLineStore.AdjustmentMismatchException.class, () ->
                kline.query(code, Market.CN, KLineStore.Period.DAILY, d1, d3, adjust, d2),
                "存量 " + adjust + " bars + adjustAsOf 非空且范围越过 asOf 必须抛异常");
            assertNotNull(exFuture.getMessage());

            // 即使查询范围不超过 asOf，存量 QFQ/HFQ 也无法按 asOf 重锚，必须显式抛异常。
            var exSlice = assertThrows(KLineStore.AdjustmentMismatchException.class, () ->
                kline.query(code, Market.CN, KLineStore.Period.DAILY, d1, d2, adjust, d2),
                "存量 " + adjust + " bars + adjustAsOf 非空不得静默返回未重锚历史切片");

            // asOf=null：旧行为保留，仍返回存量 bars（含越界查询的 3 根）。
            var legacy = kline.query(code, Market.CN, KLineStore.Period.DAILY, d1, d3, adjust);
            assertEquals(3, legacy.size(), "asOf=null 旧行为应返回全部 bars");
            assertEquals(d1, legacy.get(0).date());
            assertEquals(d3, legacy.get(2).date());
        }
    }

    // ── 3) FactorPanelStore.save 修订号竞态 ─────────────────────

    @Test
    void panelStoreSaveUsesSingleRevisionSnapshotAgainstMutableSupplier() throws Exception {
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var row = new FactorPanel.Row("600001", Map.of(Factor.MOMENTUM, 50.0), true,
            false, false, true, true, true, 0.1);
        var panel = new FactorPanel(FactorPanelStore.PANEL_VERSION, 90, asOf, "r1",
            Map.of("600001", row));
        Path root = dir.resolve("panel-race");
        var calls = new AtomicInteger();
        java.util.function.Supplier<String> flapping = () ->
            calls.getAndIncrement() == 0 ? "r1" : "r2";
        var ctor = FactorPanelStore.class.getDeclaredConstructor(
            Path.class, java.util.function.Supplier.class, boolean.class);
        ctor.setAccessible(true);
        var store = ctor.newInstance(root, flapping, true);

        // supplier 首次返回 r1（校验通过），任何后续调用返回 r2；save 必须在一次快照内落 r1 目录，
        // 不能写入 r2 目录/标记。
        assertTrue(store.save(panel), "首次 revision=r1 与 panel 匹配应保存成功");
        Path r1 = root.resolve(FactorPanelStore.PANEL_VERSION).resolve("lag90")
            .resolve("r1").resolve(asOf + ".jsonl.gz");
        Path r2Dir = root.resolve(FactorPanelStore.PANEL_VERSION).resolve("lag90").resolve("r2");
        assertTrue(Files.isRegularFile(r1), "panel 必须写入 r1 目录: " + r1);
        assertTrue(Files.isRegularFile(r1.resolveSibling(r1.getFileName() + ".ok")),
            "r1 marker 应存在");
        assertFalse(Files.exists(r2Dir), "竞态不得在 r2 目录写入任何文件");
        assertEquals(1, calls.get(), "save 只应读取一次 revision 快照: calls=" + calls.get());

        // 对照：supplier 首次即返回 r2，panel 为 r1 -> 拒绝且不写 r2。
        var calls2 = new AtomicInteger();
        java.util.function.Supplier<String> firstR2 = () ->
            calls2.getAndIncrement() == 0 ? "r2" : "r1";
        Path root2 = dir.resolve("panel-mismatch");
        var store2 = ctor.newInstance(root2, firstR2, true);
        assertFalse(store2.save(panel), "当前 revision=r2 与 panel r1 不匹配应拒绝");
        assertFalse(Files.exists(root2.resolve(FactorPanelStore.PANEL_VERSION).resolve("lag90")
            .resolve("r2")), "拒绝时不得写 r2 目录");
    }

    // ── 4) loadScoreCache 缺必填字段行跳过 ─────────────────────

    @Test
    void scoreCacheSkipsRowsMissingRequiredFieldsKeepsValidRowsAndReturnsEmptyOnAllMissing()
            throws Exception {
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        var dates = tradingDaysEnding(asOf, 130);
        String a = "600001";
        String b = "600002";
        seedStock(a, dates, 10.0, 1.002);
        seedStock(b, dates, 12.0, 1.001);
        seedFund(a, 2.0, 5.0, 1000.0, 200.0);
        seedFund(b, 1.5, 4.0, 800.0, 150.0);
        writeStocks(a, "甲", b, "乙");
        universe.snapshot(LocalDate.of(2025, 3, 3),
            new LinkedHashMap<>(Map.of(a, "甲", b, "乙")));
        var idx = new StockInfoIndex(null, universe);

        var strat0 = new CaptureStrategy("aigu");
        provider(strat0, idx, new SectorHeatService()).evaluate(asOf, snapshot(asOf),
            List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(strat0.ranked));
        var files = cacheFiles();
        assertEquals(1, files.size());
        Path cacheFile = files.get(0);
        var validLines = Files.readAllLines(cacheFile, StandardCharsets.UTF_8)
            .stream().filter(l -> !l.isBlank()).toList();
        assertEquals(2, validLines.size());
        String validB = validLines.stream()
            .filter(l -> l.contains("\"600002\"")).findFirst().orElseThrow();

        // 一行只有 code（缺全部核心评分字段）+ 一行完整 StockScore：整文件视为损坏 -> 重算全量并覆盖。
        Files.writeString(cacheFile, "{\"code\":\"600001\"}\n" + validB + "\n",
            StandardCharsets.UTF_8);
        var stratMixed = new CaptureStrategy("aigu");
        provider(stratMixed, idx, new SectorHeatService()).evaluate(asOf, snapshot(asOf),
            List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(stratMixed.ranked),
            "含缺必填字段行时整文件失效，重算全量（不返回部分子集/不抛异常）");
        assertEquals(1, cacheFiles().size(), "重算应覆盖写回同一缓存文件");
        var rewrittenMixed = Files.readAllLines(cacheFile, StandardCharsets.UTF_8)
            .stream().filter(l -> !l.isBlank()).toList();
        assertEquals(2, rewrittenMixed.size());

        // 全部都是缺字段行：load 返回空 -> 触发重算 A,B 并写回有效缓存。
        Files.writeString(cacheFile,
            "{\"code\":\"600001\"}\n{\"code\":\"600002\"}\n", StandardCharsets.UTF_8);
        var stratAllMissing = new CaptureStrategy("aigu");
        provider(stratAllMissing, idx, new SectorHeatService()).evaluate(asOf, snapshot(asOf),
            List.of(), 1_000_000);
        assertEquals(Set.of(a, b), codes(stratAllMissing.ranked),
            "全缺字段文件应视为空缓存并重算全量");
        var rewritten = Files.readAllLines(cacheFile, StandardCharsets.UTF_8)
            .stream().filter(l -> !l.isBlank()).toList();
        assertEquals(2, rewritten.size());
        for (String line : rewritten) {
            var o = JsonUtils.parseObject(line);
            assertNotNull(o, line);
            assertTrue(o.get("momentumScore") instanceof Number, "重算写回应含核心评分字段: " + line);
        }
    }
}
