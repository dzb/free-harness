package com.jujin.harness.data.db;

import com.jujin.harness.data.KLineBar;
import com.jujin.harness.data.Market;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.DatabaseBuilder;
import com.jujin.freeway.db.PoolConfig;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/**
 * 开放复权因子事件机制测试 — 事件表 CRUD + 事件→每日因子生成 + 链路集成。
 *
 * <p>算例沿用 AdjustmentFactorStoreTest：raw 收盘 10..14 后除权跳空至
 * 12.2727（10 派 0.5 送 1），事件法生成的每日因子应与比值法一致：
 * 除权前 0.8766…，除权日起 1。
 */
class CorporateEventStoreTest {

    private static Database db;
    private static CorporateEventStore eventStore;
    private static AdjustmentFactorStore factorStore;
    private static KlineStore klineStore;

    private static final Market CN = Market.CN;

    @BeforeAll
    static void setUp() {
        String url = "jdbc:sqlite:/tmp/corp-" + System.nanoTime() + ".db?busy_timeout=10000";
        db = DatabaseBuilder.from(PoolConfig.defaults(url, "sa", "")).build();
        eventStore = new CorporateEventStore(db);
        factorStore = new AdjustmentFactorStore(db);
        klineStore = new KlineStore(db, factorStore);
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    private static final BigDecimal P_PRIME =
        new BigDecimal("13.5").divide(new BigDecimal("1.1"), 4, RoundingMode.HALF_UP);

    private static List<KLineBar> rawBars() {
        var bars = new ArrayList<KLineBar>();
        for (int i = 1; i <= 10; i++) {
            var d = LocalDate.of(2026, 1, i);
            BigDecimal c = i <= 5
                ? new BigDecimal("9").add(new BigDecimal(i))
                : (i == 6 ? P_PRIME : new BigDecimal("11").add(new BigDecimal(i)));
            bars.add(new KlineStore.Bar(d, c, c, c, c, 1000L, BigDecimal.ZERO,
                KlineStore.ADJUST_NONE));
        }
        return bars;
    }

    private static CorporateEventStore.CorporateEvent exEvent() {
        return new CorporateEventStore.CorporateEvent(LocalDate.of(2026, 1, 6),
            new BigDecimal("0.5"), new BigDecimal("0.1"),
            BigDecimal.ZERO, BigDecimal.ZERO, "test");
    }

    private static BigDecimal scale(BigDecimal v) {
        return v.setScale(4, RoundingMode.HALF_UP);
    }

    // ═══════════════════════════════════════════════════════════════
    // 事件表 CRUD（开放写入）
    // ═══════════════════════════════════════════════════════════════

    @Test
    void eventCrud_roundTrip() {
        String code = "600010";
        assertEquals(0, eventStore.count(code, CN));
        assertEquals(1, eventStore.upsertEvents(code, CN, List.of(exEvent())));
        assertEquals(1, eventStore.count(code, CN));
        var loaded = eventStore.events(code, CN);
        assertEquals(1, loaded.size());
        assertEquals(LocalDate.of(2026, 1, 6), loaded.get(0).exDate());
        assertEquals(0, new BigDecimal("0.5").compareTo(loaded.get(0).dividendPerShare()));
        assertEquals("test", loaded.get(0).source());
        // 幂等覆盖
        eventStore.upsertEvents(code, CN, List.of(exEvent()));
        assertEquals(1, eventStore.count(code, CN));
        // 删除
        assertEquals(1, eventStore.deleteEvents(code, CN));
        assertEquals(0, eventStore.count(code, CN));
    }

    // ═══════════════════════════════════════════════════════════════
    // 事件 → 每日因子（与比值法一致的算例）
    // ═══════════════════════════════════════════════════════════════

    @Test
    void generateFactorsFromEvents_matchesRatioMethod() {
        var factors = AdjustmentFactorStore.generateFactorsFromEvents(rawBars(),
            List.of(exEvent()));
        assertEquals(10, factors.size());
        // 除权前 factor = (14-0.5)/(1.1×14) = 0.87662…（与比值法一致）
        BigDecimal expected = new BigDecimal("13.5").divide(new BigDecimal("15.4"),
            8, RoundingMode.HALF_UP);
        for (int i = 0; i < 5; i++) {
            assertEquals(expected, factors.get(i).factor(), "d" + (i + 1) + " 因子");
        }
        // 除权日起 factor = 1
        for (int i = 5; i < 10; i++) {
            assertEquals(0, BigDecimal.ONE.compareTo(factors.get(i).factor()),
                "d" + (i + 1) + " 因子应为 1");
        }
        // 与比值法交叉校验：同一事件结构下两条路径生成相同因子
        var ratioFactors = AdjustmentFactorStore.factorsFromRatio(
            AdjustmentFactorStore.applyFactors(rawBars(), factors, KlineStore.ADJUST_QFQ),
            rawBars());
        for (int i = 0; i < 10; i++) {
            BigDecimal diff = factors.get(i).factor().subtract(ratioFactors.get(i).factor()).abs();
            assertTrue(diff.compareTo(new BigDecimal("0.0001")) < 0,
                "d" + (i + 1) + " 事件法与比值法应一致(±0.0001): "
                + factors.get(i).factor() + " vs " + ratioFactors.get(i).factor());
        }
    }

    @Test
    void generateFactorsFromEvents_noEventsReturnsEmpty() {
        assertTrue(AdjustmentFactorStore.generateFactorsFromEvents(rawBars(), List.of()).isEmpty());
        assertTrue(AdjustmentFactorStore.generateFactorsFromEvents(List.of(),
            List.of(exEvent())).isEmpty());
    }

    // ═══════════════════════════════════════════════════════════════
    // 链路集成：事件 → 因子表 → 复权查询
    // ═══════════════════════════════════════════════════════════════

    @Test
    void eventToAdjustedQuery_integration() {
        String code = "600011";
        // 1. raw 入库
        klineStore.upsert(rawBars(), code, CN, KlineStore.Period.DAILY, KlineStore.ADJUST_NONE);
        // 2. 手动事件写入（模拟 POST /api/data/factors）
        eventStore.upsertEvents(code, CN, List.of(exEvent()));
        // 3. 事件 → 因子
        var factors = AdjustmentFactorStore.generateFactorsFromEvents(
            klineStore.query(code, CN, KlineStore.Period.DAILY,
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 10), KlineStore.ADJUST_NONE),
            eventStore.events(code, CN));
        factorStore.upsertFactors(code, CN, factors);
        // 4. 复权查询
        var qfq = klineStore.query(code, CN, KlineStore.Period.DAILY,
            LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 10), KlineStore.ADJUST_QFQ);
        BigDecimal expected = new BigDecimal("13.5").divide(new BigDecimal("15.4"),
            8, RoundingMode.HALF_UP);
        assertEquals(scale(new BigDecimal("10").multiply(expected)), qfq.get(0).close());
        assertEquals(scale(rawBars().get(5).close()), qfq.get(5).close());
    }

    @Test
    void deleteFactors_andForceRatioRecalc() {
        String code = "600012";
        // raw 入库 + 事件法生成因子
        klineStore.upsert(rawBars(), code, CN, KlineStore.Period.DAILY, KlineStore.ADJUST_NONE);
        eventStore.upsertEvents(code, CN, List.of(exEvent()));
        var eventFactors = AdjustmentFactorStore.generateFactorsFromEvents(
            klineStore.query(code, CN, KlineStore.Period.DAILY,
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 10), KlineStore.ADJUST_NONE),
            eventStore.events(code, CN));
        factorStore.upsertFactors(code, CN, eventFactors);
        assertEquals(10, factorStore.count(code, CN));
        // 删除因子（重算准备）
        assertEquals(10, factorStore.deleteFactors(code, CN));
        assertEquals(0, factorStore.count(code, CN));
        // 重新生成（模拟 forceSyncFromRatio 的删除+比值路径）
        var ratioFactors = AdjustmentFactorStore.factorsFromRatio(
            AdjustmentFactorStore.applyFactors(rawBars(), eventFactors, KlineStore.ADJUST_QFQ),
            rawBars());
        factorStore.upsertFactors(code, CN, ratioFactors);
        assertEquals(10, factorStore.count(code, CN));
        // 复权查询仍正确
        var qfq = klineStore.query(code, CN, KlineStore.Period.DAILY,
            LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 10), KlineStore.ADJUST_QFQ);
        BigDecimal adj = new BigDecimal("13.5").divide(new BigDecimal("15.4"),
            8, RoundingMode.HALF_UP);
        assertEquals(scale(new BigDecimal("10").multiply(adj)), qfq.get(0).close());
    }
}
