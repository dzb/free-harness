package com.jujin.harness.strategy;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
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
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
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

import static org.junit.jupiter.api.Assertions.*;

/** B6 最终回归：custom ScoringSignalProvider 不得对存量 QFQ/HFQ bars 静默成功；raw+factor 正常。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6CustomStoredAdjustRegressionTest {

    private static final List<String> KEYS = List.of(
        "harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir");

    private static final LocalDate AS_OF = LocalDate.of(2026, 11, 2);
    private static final String CODE = "600011";

    @TempDir
    Path dir;

    private final Map<String, String> oldProps = new LinkedHashMap<>();
    private Database db;
    private KLineStore kline;
    private AdjustmentFactorStore factorStore;
    private FundamentalsStore fin;

    @BeforeEach
    void setUp() throws Exception {
        for (String k : KEYS) oldProps.put(k, System.getProperty(k));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        Files.createDirectories(DataLayout.cacheDir());
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("custom-stored.db") + "?busy_timeout=10000", "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        kline = new KLineStore(db, factorStore);
        fin = new FundamentalsStore(db);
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

    private static MarketSnapshot snapshot(LocalDate date) {
        return new MarketSnapshot(date, Market.CN, Map.of(), Map.of(), Map.of(),
            0, 0, 60, 0, 2, null, c -> List.of(), MarketSnapshot.PHASE_FULL);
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

    private static final class Fixture {
        CaptureStrategy strategy;
        ScoringSignalProvider provider;
        Path customCacheDir;
    }

    /**
     * 构造带完整资金/基本面/面板的 custom 评分夹具；adjust 为 NONE 时写 raw + factor=1，
     * 为 QFQ/HFQ 时写存量同口径 bars（无 raw/factor 可重锚）。
     */
    private Fixture fixture(String storedAdjust) throws Exception {
        Files.createDirectories(DataLayout.cacheDir());
        Files.writeString(DataLayout.cacheDir().resolve("stocks.jsonl"),
            "{\"code\":\"" + CODE + "\",\"name\":\"测试股\",\"market\":\"CN\","
                + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n",
            StandardCharsets.UTF_8);

        var dates = tradingDaysEnding(AS_OF, 160);
        var bars = new ArrayList<KLineBar>();
        var factors = new ArrayList<AdjustmentFactorStore.Factor>();
        for (int i = 0; i < dates.size(); i++) {
            double close = 10.0 + i * 0.05;
            long volume = 5_000_000L;
            BigDecimal p = BigDecimal.valueOf(close).setScale(4, RoundingMode.HALF_UP);
            bars.add(new KLineStore.Bar(dates.get(i), p, p, p, p, volume,
                p.multiply(BigDecimal.valueOf(volume)), storedAdjust));
            factors.add(new AdjustmentFactorStore.Factor(dates.get(i), BigDecimal.ONE));
        }
        assertTrue(kline.upsert(bars, CODE, Market.CN, KLineStore.Period.DAILY,
            storedAdjust) > 0);
        if (KLineStore.ADJUST_NONE.equals(storedAdjust)) {
            factorStore.upsertFactors(CODE, Market.CN, factors);
        }

        // 基本面（可见于 AS_OF）。
        fin.upsert(CODE, List.of(new FundamentalsClient.FinIndicator(
            "2025-12-31", "2026-02-01", "年报",
            1000.0, 10.0, 200.0, 10.0, 40.0, 20.0, 15.0, 10.0,
            2.0, 5.0, 30.0, 2.0, 2.0, 1_000_000_000.0, 500_000_000.0)));

        // 资金流与新闻缓存（注入目录同源、同步写入）。
        Path injected = dir.resolve("injected-cache");
        var news = new NewsCache(injected);
        var flow = new FundFlowCache(injected);
        Files.writeString(news.directory().resolve(CODE + ".jsonl"),
            "{\"date\":\"" + AS_OF.minusDays(5) + "\",\"title\":\"重大利好\","
                + "\"text\":\"订单增长盈利改善\"}\n", StandardCharsets.UTF_8);
        Files.writeString(flow.directory().resolve(CODE + ".jsonl"),
            "{\"date\":\"" + AS_OF.minusDays(5) + "\",\"content\":\"主力流入\"}\n",
            StandardCharsets.UTF_8);

        // 自定义因子面板 + 画像。
        var registry = new FactorDslRegistry(dir.resolve("registry"));
        var draft = registry.createDraft("fa", "fa", "",
            "factor fa { value: close; }", List.of(), "u");
        assertTrue(draft.ok(), draft.code() + " " + draft.message());
        assertTrue(registry.markValidated("fa", 1, "v").ok());
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        var key = panels.key("custom:fa@1", Map.of(), "CN");
        panels.write(key, AS_OF.toString(), Map.of(CODE, 77.0));

        var sector = new SectorHeatService();
        var engine = new FactorEngine(kline, fin, flow, news, sector, null, null);
        var index = new StockInfoIndex(null);
        var profile = new CustomScoringProfile("pa", "pa", Map.of("custom:fa@1", 1.0));
        var strategy = new CaptureStrategy();
        var provider = new ScoringSignalProvider(strategy, index, engine, kline, fin, sector)
            .withCustomScoring(profile, new DefaultCustomFactorScorer(), panels, Map.of());
        var f = new Fixture();
        f.strategy = strategy;
        f.provider = provider;
        f.customCacheDir = DataLayout.outputsDir().resolve("score-cache").resolve("custom");
        return f;
    }

    private static boolean hasJsonl(Path dir) throws Exception {
        if (!Files.isDirectory(dir)) return false;
        try (var s = Files.list(dir)) {
            return s.anyMatch(p -> p.getFileName().toString().endsWith(".jsonl"));
        }
    }

    private void assertStoredFails(String storedAdjust) throws Exception {
        var f = fixture(storedAdjust);
        assertFalse(Files.exists(f.customCacheDir) && hasJsonl(f.customCacheDir),
            "前置：执行前不应有 custom cache");
        var ex = assertThrows(KLineStore.AdjustmentMismatchException.class,
            () -> f.provider.evaluate(AS_OF, snapshot(AS_OF), List.of(), 1_000_000),
            "存量 " + storedAdjust + " bars 的 custom 评分必须显式抛 AdjustmentMismatchException");
        assertNotNull(ex.getMessage());
        assertTrue(f.strategy.ranked.isEmpty(), "异常前不得产出/返回 score");
        assertFalse(hasJsonl(f.customCacheDir),
            "存量 " + storedAdjust + " 失败时不得写 score cache 文件");
    }

    @Test
    void customScoringRejectsStoredQfqBars() throws Exception {
        assertStoredFails(KLineStore.ADJUST_QFQ);
    }

    @Test
    void customScoringRejectsStoredHfqBars() throws Exception {
        assertStoredFails(KLineStore.ADJUST_HFQ);
    }

    @Test
    void customScoringScoresNormallyForRawWithFactorOneControl() throws Exception {
        var f = fixture(KLineStore.ADJUST_NONE);
        assertDoesNotThrow(() -> f.provider.evaluate(AS_OF, snapshot(AS_OF),
            List.of(), 1_000_000), "raw + factor=1 对照数据应正常评分");
        assertEquals(1, f.strategy.ranked.size(), "应返回 1 只评分: " + f.strategy.ranked);
        var s = f.strategy.ranked.get(0);
        assertEquals(CODE, s.code());
        assertEquals(77.0, s.compositeFor("momentum"), 1e-9, "自定义因子值 77 应生效");
        assertTrue(hasJsonl(f.customCacheDir), "正常评分应写入 custom score cache");
    }
}
