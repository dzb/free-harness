package com.jujin.harness.strategy;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.KLineCacheManager;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import com.jujin.harness.strategy.research.AiguSignalStudy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 最新 P1 独立回归（strategy 侧）：volume 单位换算/参与率、isNewListing 保守关闭、AiguSignalStudy forward 尾部。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6FinalP1StrategyRegressionTest {

    private static final List<String> KEYS = List.of(
        "harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir");

    @TempDir
    Path dir;

    private final Map<String, String> oldProps = new LinkedHashMap<>();
    private Database db;
    private KLineStore kline;
    private AdjustmentFactorStore factorStore;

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
            "jdbc:sqlite:" + dir.resolve("p1-strategy.db") + "?busy_timeout=10000", "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        kline = new KLineStore(db, factorStore);
    }

    @AfterEach
    void tearDown() {
        KLineCacheManager.clear();
        if (db != null) db.close();
        for (var e : oldProps.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static KLineStore.Bar bar(LocalDate d, long volume) {
        BigDecimal p = new BigDecimal("10.0000");
        return new KLineStore.Bar(d, p, p, p, p, volume, new BigDecimal("1000000"),
            KLineStore.ADJUST_NONE);
    }

    private static List<LocalDate> tradingDaysStarting(LocalDate from, int n) {
        var out = new ArrayList<LocalDate>();
        for (LocalDate d = from; out.size() < n; d = d.plusDays(1)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(d);
        }
        return out;
    }

    // ── 1) volume 手→股换算与参与率上限 ────────────────────────

    @Test
    void volumeConvertsLotsToSharesForNon688AndParticipationCapUsesShares() {
        LocalDate d = LocalDate.of(2025, 3, 10);
        // 600519 非 688：库内 canonical=手，3000 手 = 30 万股。
        kline.upsert(List.of(bar(d, 3000)), "600519", Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        // 688001：canonical=股，不乘 100。
        kline.upsert(List.of(bar(d, 5000)), "688001", Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        KLineCacheManager.clear();
        var access = new KLineMarketDataAccess(kline, new IndexKLineStore(db), null, null);
        assertEquals(300_000.0, access.volume("600519", Market.CN, d), 1e-9,
            "3000 手应换算为 300,000 股");
        assertEquals(5_000.0, access.volume("688001", Market.CN, d), 1e-9,
            "688 成交量已是股，不再乘 100");

        // 10% 参与率：300,000 × 10% = 30,000 股（不是 300 股）。
        var cfg = new BacktestConfig(d, d, 10_000_000, "SH000905", 0);
        var snapNon688 = new MarketSnapshot(d, Market.CN, Map.of("600519", 10.0), Map.of(),
            Map.of("600519", false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        var pm = new BacktestPortfolio(10_000_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm.apply(List.of(new Order.Enter("600519", "茅台", 0, 10.0, "买", 80, 1000)),
            snapNon688, cfg);
        assertEquals(30_000, pm.positions().get(0).shares(), 1e-9,
            "3000 手→30 万股 × 10% 参与率 = 30,000 股");
        var fill = pm.fillsToday().get(0);
        assertEquals(30_000, fill.shares(), 1e-9);
        assertEquals(300_000.0, fill.amount(), 1e-9);
        assertEquals(378.0, fill.fee(), 1e-9, "30万买费=佣金75+过户3+滑点300");

        // 688：5000 股 × 10% 参与率 = 500 股。
        var snap688 = new MarketSnapshot(d, Market.CN, Map.of("688001", 10.0), Map.of(),
            Map.of("688001", false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        var pm688 = new BacktestPortfolio(10_000_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm688.apply(List.of(new Order.Enter("688001", "科创", 0, 10.0, "买", 80, 100)),
            snap688, cfg);
        assertEquals(500, pm688.positions().get(0).shares(), 1e-9,
            "688 5000 股 × 10% = 500 股（不乘 100）");
    }

    // ── 2) isNewListing 一律 false + 老股涨跌停正常 ──────────────

    @Test
    void isNewListingAlwaysFalseAndOldStockPriceLimitsStillEnforced() {
        LocalDate start = LocalDate.of(2025, 3, 3);
        var days = tradingDaysStarting(start, 6);
        // 市场最早日 days0 已有 600000 数据；600519 类晚于市场最早日（截断历史）；
        // 600002 真正晚 4 日才有数据 —— 全部不得视为新股豁免。
        kline.upsert(List.of(bar(days.get(0), 1000)), "600000", Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        var oldBars = new ArrayList<KLineBar>();
        for (int i = 2; i <= 5; i++) oldBars.add(bar(days.get(i), 1000));
        kline.upsert(oldBars, "600519", Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_NONE);
        var newBars = new ArrayList<KLineBar>();
        for (int i = 4; i <= 5; i++) newBars.add(bar(days.get(i), 1000));
        kline.upsert(newBars, "600002", Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_NONE);
        KLineCacheManager.clear();
        var access = new KLineMarketDataAccess(kline, new IndexKLineStore(db), null, null);
        assertFalse(access.isNewListing("600519", Market.CN, days.get(2)),
            "历史起点晚于市场最早日的老股不得判为新股");
        assertFalse(access.isNewListing("600519", Market.CN, days.get(3)));
        assertFalse(access.isNewListing("600002", Market.CN, days.get(4)),
            "无真实上市日数据源时真新股也保守不豁免");
        assertFalse(access.isNewListing("600000", Market.CN, days.get(0)));
        assertFalse(access.isNewListing("600519", Market.CN, days.get(5)));

        // DefaultBroker 对老股（600519）正常执行 10% 涨跌停：前收 10 → 涨停 11、跌停 9。
        LocalDate d4 = days.get(4);
        var broker = DefaultBroker.standard();
        var snapUp = new MarketSnapshot(d4, Market.CN, Map.of("600519", 11.0), Map.of(),
            Map.of("600519", false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        assertFalse(broker.isBuyableAt("600519", 11.0, snapUp), "老股涨停 11.0 不可买");
        var snapBelow = new MarketSnapshot(d4, Market.CN, Map.of("600519", 10.9), Map.of(),
            Map.of("600519", false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        assertTrue(broker.isBuyableAt("600519", 10.9, snapBelow), "老股 10.9 可买");
        var pos = new Position("600519", "茅台", "x", 100, 10.0,
            days.get(0), days.get(0), 10.0);
        var snapDown = new MarketSnapshot(d4, Market.CN, Map.of("600519", 9.0), Map.of(),
            Map.of("600519", false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        assertFalse(broker.isSellableAt(pos, 9.0, snapDown), "老股跌停 9.0 不可卖");
        var snapAbove = new MarketSnapshot(d4, Market.CN, Map.of("600519", 9.1), Map.of(),
            Map.of("600519", false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        assertTrue(broker.isSellableAt(pos, 9.1, snapAbove), "老股 9.1 可卖");

        // 真新股 600002 也保守执行涨跌停（第 5 日 11.0 相对前收 10 不可买）。
        LocalDate d5 = days.get(5);
        var newSnap = new MarketSnapshot(d5, Market.CN, Map.of("600002", 11.0), Map.of(),
            Map.of("600002", false), 0, 0, 50, 0, 1, access, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        assertFalse(broker.isBuyableAt("600002", 11.0, newSnap),
            "isNewListing 保守 false 时新股也不豁免涨跌停");
    }

    // ── 7) AiguSignalStudy forward 尾部样本保留 ────────────────

    private static KLineStore.Bar studyBar(LocalDate d, double close) {
        BigDecimal o = new BigDecimal("10.0000");
        BigDecimal c = BigDecimal.valueOf(close).setScale(4, java.math.RoundingMode.HALF_UP);
        BigDecimal hi = c.max(o);
        BigDecimal lo = c.min(o);
        return new KLineStore.Bar(d, o, hi, lo, c, 1_000_000L, new BigDecimal("10000000"),
            KLineStore.ADJUST_NONE);
    }

    @Test
    void aiguSignalStudyForwardKeepsTailTriggerWhenFullHorizonAvailable() throws Exception {
        LocalDate start = LocalDate.of(2025, 1, 1);
        var dates = new ArrayList<LocalDate>();
        var stockBars = new ArrayList<KLineBar>();
        var benchBars = new ArrayList<KLineBar>();
        // 200 根 K 线；i=178 的触发日仍有完整 20 日 forward（exit=178+1+20=199 最后一日）。
        for (int i = 0; i < 200; i++) {
            LocalDate d = start.plusDays(i);
            dates.add(d);
            double sc = 10.0;
            double bc = 10.0;
            if (i == 184) { sc = 10.5; bc = 10.25; }
            if (i == 189) { sc = 11.0; bc = 10.5; }
            if (i == 199) { sc = 12.0; bc = 11.0; }
            stockBars.add(studyBar(d, sc));
            benchBars.add(studyBar(d, bc));
        }
        Class<?> sessionCls = Class.forName(
            "com.jujin.harness.strategy.research.AiguSignalStudy$Session");
        var sCtor = sessionCls.getDeclaredConstructor(LocalDate.class, String.class,
            String.class, double.class);
        sCtor.setAccessible(true);
        Class<?> benchCls = Class.forName(
            "com.jujin.harness.strategy.research.AiguSignalStudy$Benchmark");
        var bCtor = benchCls.getDeclaredConstructor(List.class);
        bCtor.setAccessible(true);
        Object benchmark = bCtor.newInstance(benchBars);
        Method forward = AiguSignalStudy.class.getDeclaredMethod("forward",
            sessionCls, List.class, benchCls);
        forward.setAccessible(true);

        // 尾部但仍有完整 20 日 horizon 的触发样本 → 参与 fwd 统计（非 null，收益正确）。
        Object tailSession = sCtor.newInstance(dates.get(178), "600519",
            "R2_BULL_REVERSAL", 80.0);
        Object tailFuture = forward.invoke(null, tailSession, stockBars, benchmark);
        assertNotNull(tailFuture, "尾部可算满 20 日的触发样本必须保留参与 forward 统计");
        Class<?> futureCls = tailFuture.getClass();
        Method fwd5 = futureCls.getDeclaredMethod("fwd5");
        Method fwd10 = futureCls.getDeclaredMethod("fwd10");
        Method fwd20 = futureCls.getDeclaredMethod("fwd20");
        Method ex5 = futureCls.getDeclaredMethod("excess5");
        Method ex10 = futureCls.getDeclaredMethod("excess10");
        Method ex20 = futureCls.getDeclaredMethod("excess20");
        for (Method m : List.of(fwd5, fwd10, fwd20, ex5, ex10, ex20)) m.setAccessible(true);
        assertEquals(0.05, (double) fwd5.invoke(tailFuture), 1e-9);
        assertEquals(0.10, (double) fwd10.invoke(tailFuture), 1e-9);
        assertEquals(0.20, (double) fwd20.invoke(tailFuture), 1e-9);
        assertEquals(0.025, (double) ex5.invoke(tailFuture), 1e-9);
        assertEquals(0.05, (double) ex10.invoke(tailFuture), 1e-9);
        assertEquals(0.10, (double) ex20.invoke(tailFuture), 1e-9);

        // 再往后 1 日（i=179）已不足 20 日完整 horizon → 必须丢弃（返回 null）。
        Object beyondSession = sCtor.newInstance(dates.get(179), "600519",
            "R2_BULL_REVERSAL", 80.0);
        assertNull(forward.invoke(null, beyondSession, stockBars, benchmark),
            "末端不足完整 20 日 horizon 的样本不得用最后一日冒充 fwd20");
    }
}
