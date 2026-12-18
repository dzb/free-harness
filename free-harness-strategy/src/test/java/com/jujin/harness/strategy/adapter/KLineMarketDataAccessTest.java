package com.jujin.harness.strategy.adapter;

import com.jujin.harness.backtest.engine.KLineCacheManager;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 回测未来数据泄漏回归 — barsThrough 复用价格缓存（窗口含 date+10）时必须截断到决策日。
 * 审计实证：isTrapDay→DistributionDayDetector 按"最后一根=决策日"判定，
 * 未截断时出货指纹打在次日（未来）K 线上，回测出场决策被未来污染。
 */
class KLineMarketDataAccessTest {

    private static Database db;
    private static KLineStore store;
    private static AdjustmentFactorStore factorStore;
    private static KLineMarketDataAccess access;

    @TempDir
    static java.nio.file.Path tempDir;

    @BeforeAll
    static void setUp() {
        // 不用字面量 /tmp：Windows 无该路径，连接池 warm up 会直接失败
        String url = "jdbc:sqlite:" + tempDir.resolve("kmda.db") + "?busy_timeout=10000";
        db = Database.create(PoolConfig.defaults(url, "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        store = new KLineStore(db, factorStore);
        access = new KLineMarketDataAccess(store, null, null, null);
    }

    @AfterAll
    static void tearDown() {
        KLineCacheManager.clear();
        db.close();
    }

    private static KLineBar flat(LocalDate d, int vol) {
        BigDecimal c = new BigDecimal("10");
        return new KLineStore.Bar(d, c, c.add(new BigDecimal("0.05")),
            c.subtract(new BigDecimal("0.05")), c, vol, new BigDecimal("1e6"));
    }

    /** 出货日线：放量 + 长上影 + 收盘低位。 */
    private static KLineBar distribution(LocalDate d) {
        return new KLineStore.Bar(d, new BigDecimal("10.3"), new BigDecimal("13"),
            new BigDecimal("10.2"), new BigDecimal("10.35"), 3000L, new BigDecimal("3e6"));
    }

    @Test
    void resetRunCaches_dropsAllDerivedWindows() {
        String code = "000002";
        KLineCacheManager.clear();
        KLineCacheManager.put(code, java.util.List.of(
            flat(LocalDate.of(2026, 3, 13), 1000)));
        access.resetRunCaches();
        assertEquals(0, KLineCacheManager.size(), "回测开始前旧窗口缓存必须整体丢弃");
    }

    @Test
    void isTrapDay_truncatesFutureBarsFromPriceCache() {
        String code = "300999";
        LocalDate decision = LocalDate.of(2026, 3, 13);
        var bars = new ArrayList<KLineBar>();
        for (int i = 20; i >= 1; i--) bars.add(flat(decision.minusDays(i), 1000));
        bars.add(distribution(decision));
        // 模拟 getCachedClosePrice 建的 [date-100, date+10] 缓存 — 含两根未来"干净"日
        bars.add(flat(decision.plusDays(1), 1000));
        bars.add(flat(decision.plusDays(2), 1000));

        KLineCacheManager.clear();
        KLineCacheManager.put(code, bars);
        assertTrue(KLineCacheManager.get(code)
            .get(KLineCacheManager.get(code).size() - 1).date().isAfter(decision),
            "前提：缓存末根是未来日（未截断时检测器将评未来 K 线）");

        assertTrue(access.isTrapDay(code, Market.CN, decision),
            "决策日出货指纹必须命中 — barsThrough 应截断到 date，与缓存是否含未来无关");
        KLineCacheManager.clear();
    }

    @Test
    void isTrapDay_cacheMissPathEndsAtDecisionDay() {
        String code = "300998";
        LocalDate decision = LocalDate.of(2026, 3, 13);
        var bars = new ArrayList<KLineBar>();
        for (int i = 20; i >= 1; i--) bars.add(flat(decision.minusDays(i), 1000));
        bars.add(distribution(decision));
        var factors = new ArrayList<AdjustmentFactorStore.Factor>();
        for (var b : bars) factors.add(new AdjustmentFactorStore.Factor(b.date(), BigDecimal.ONE));
        store.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        factorStore.upsertFactors(code, Market.CN, factors);
        KLineCacheManager.clear();
        assertTrue(access.isTrapDay(code, Market.CN, decision));
        KLineCacheManager.clear();
    }

    @Test
    void zeroVolumeBarIsUntradable() {
        LocalDate d = LocalDate.of(2026, 3, 16);
        String zero = "300997";
        String normal = "300996";
        BigDecimal c = new BigDecimal("10");
        store.upsert(java.util.List.of(new KLineStore.Bar(d, c, c, c, c, 0L,
            BigDecimal.ZERO)), zero, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        store.upsert(java.util.List.of(new KLineStore.Bar(d, c, c, c, c, 100L,
            new BigDecimal("1000"))), normal, Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_NONE);
        KLineCacheManager.clear();
        assertFalse(access.hasBarOn(zero, Market.CN, d), "零成交量 bar 视为不可交易");
        assertTrue(access.openPrice(zero, Market.CN, d).isEmpty());
        assertTrue(access.hasBarOn(normal, Market.CN, d));
        assertTrue(access.openPrice(normal, Market.CN, d).isPresent());
        KLineCacheManager.clear();
    }
}
