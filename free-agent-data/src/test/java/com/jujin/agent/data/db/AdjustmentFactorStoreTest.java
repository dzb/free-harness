package com.jujin.agent.data.db;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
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
 * 复权因子存储与复权计算测试 — 手工算例验证（V2 raw + 因子方案）。
 *
 * <p>算例（含除权跳空，贴近真实行情）：d1..d5 raw 收盘 10..14；d6 除权：
 * 每股分红 0.5 + 10 送 1 → 除权参考价 P' = (14 − 0.5) / 1.1 = 12.2727…，
 * 即 d6 raw 跳空至 P'；d7..d10 继续 13..16。
 * 事件系数 adj = P'/14 = 0.87662…；前复权：d1..d5 × adj，d6 起不变，
 * 且 d5 复权价 = d6 raw 价（跳空被抹平，序列连续）。
 */
class AdjustmentFactorStoreTest {

    private static Database db;
    private static AdjustmentFactorStore factorStore;
    private static KlineStore klineStore;

    private static final Market CN = Market.CN;

    @BeforeAll
    static void setUp() {
        String url = "jdbc:h2:mem:factor_test" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        db = DatabaseBuilder.from(PoolConfig.defaults(url, "sa", "")).build();
        factorStore = new AdjustmentFactorStore(db);
        klineStore = new KlineStore(db, factorStore);
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    /** 除权参考价（4 位小数）：(14 − 0.5) / 1.1。 */
    private static final BigDecimal P_PRIME =
        new BigDecimal("13.5").divide(new BigDecimal("1.1"), 4, RoundingMode.HALF_UP);

    /** 事件系数 adj（8 位小数）：P' / 14。 */
    private static BigDecimal expectedAdj() {
        return new BigDecimal("13.5").divide(new BigDecimal("15.4"), 8, RoundingMode.HALF_UP);
    }

    /** raw 序列：d1..d5 = 10..14（无跳空），d6 = 除权跳空价 P'，d7..d10 = 13..16。 */
    private static List<KLineBar> rawBars() {
        var bars = new ArrayList<KLineBar>();
        for (int i = 1; i <= 10; i++) {
            var d = LocalDate.of(2026, 1, i);
            BigDecimal c = i <= 5
                ? new BigDecimal("9").add(new BigDecimal(i))   // 10..14
                : (i == 6 ? P_PRIME                            // 除权跳空价
                    : new BigDecimal("11").add(new BigDecimal(i))); // 13..16
            bars.add(new KlineStore.Bar(d, c, c.add(BigDecimal.ONE), c.subtract(BigDecimal.ONE),
                c, 1000L, BigDecimal.ZERO, KlineStore.ADJUST_NONE));
        }
        return bars;
    }

    private static List<AdjustmentFactorStore.FactorEvent> events() {
        return List.of(new AdjustmentFactorStore.FactorEvent(
            LocalDate.of(2026, 1, 6), new BigDecimal("0.5"), new BigDecimal("0.1"),
            BigDecimal.ZERO, BigDecimal.ZERO));
    }

    private static BigDecimal scale(BigDecimal v) {
        return v.setScale(4, RoundingMode.HALF_UP);
    }

    // ═══════════════════════════════════════════════════════════════
    // 纯计算层
    // ═══════════════════════════════════════════════════════════════

    @Test
    void forwardAdjusted_appliesFactorToHistoryOnly() {
        var adjusted = AdjustmentFactorStore.toForwardAdjusted(rawBars(), events());
        assertEquals(10, adjusted.size());
        BigDecimal adj = expectedAdj();
        // d1..d5 历史价压缩
        for (int i = 0; i < 5; i++) {
            var raw = rawBars().get(i);
            var a = adjusted.get(i);
            assertEquals(scale(raw.close().multiply(adj)), a.close(),
                "d" + (i + 1) + " 前复权收盘错误");
            assertEquals(KlineStore.ADJUST_QFQ, a.adjust());
        }
        // d6 起（除权日及之后）不变（bar 经计算层统一 4 位小数输出）
        for (int i = 5; i < 10; i++) {
            assertEquals(scale(rawBars().get(i).close()), adjusted.get(i).close(),
                "d" + (i + 1) + " 不应被调整");
        }
        // 连续性：d5 复权价 ≈ d6 raw 价（除权跳空被抹平）
        assertEquals(scale(rawBars().get(5).close()), adjusted.get(4).close());
        // 最后一日（锚点）复权价 = raw 价
        assertEquals(scale(rawBars().get(9).close()), adjusted.get(9).close());
    }

    @Test
    void forwardAdjusted_noEventsReturnsOriginal() {
        var bars = rawBars();
        var out = AdjustmentFactorStore.toForwardAdjusted(bars, List.of());
        assertEquals(bars, out);
    }

    @Test
    void forwardAdjusted_emptyInput() {
        assertTrue(AdjustmentFactorStore.toForwardAdjusted(List.of(), events()).isEmpty());
    }

    @Test
    void backwardAdjusted_anchorAtFirstDay() {
        var hfq = AdjustmentFactorStore.toBackwardAdjusted(rawBars(), events());
        assertEquals(10, hfq.size());
        // 后复权：首日不变（锚点）
        assertEquals(scale(rawBars().get(0).close()), hfq.get(0).close());
        assertEquals(KlineStore.ADJUST_HFQ, hfq.get(0).adjust());
        // 除权日及之后放大：hfq 除权日 = 除权前价格（跳空被补回）
        assertEquals(scale(rawBars().get(4).close()), hfq.get(5).close());
        // 末价放大：18 / adj ≈ 20.53 > 18
        assertTrue(hfq.get(9).close().compareTo(scale(rawBars().get(9).close())) > 0,
            "后复权末价应高于 raw 末价");
    }

    // ═══════════════════════════════════════════════════════════════
    // 存储集成：raw + 因子 → KlineStore.query(adjust)
    // ═══════════════════════════════════════════════════════════════

    @Test
    void klineStoreAdjustedQuery_rawStorageWithFactors() {
        String code = "600001";
        klineStore.upsert(rawBars(), code, CN, KlineStore.Period.DAILY, KlineStore.ADJUST_NONE);
        factorStore.upsert(code, CN, events());

        var from = LocalDate.of(2026, 1, 1);
        var to = LocalDate.of(2026, 1, 10);

        // NONE → 原价直读（H2 DECIMAL(12,4) 统一 4 位小数）
        var raw = klineStore.query(code, CN, KlineStore.Period.DAILY, from, to, KlineStore.ADJUST_NONE);
        assertEquals(scale(new BigDecimal("10")), raw.get(0).close());

        // QFQ → 因子计算
        var qfq = klineStore.query(code, CN, KlineStore.Period.DAILY, from, to, KlineStore.ADJUST_QFQ);
        assertEquals(scale(new BigDecimal("10").multiply(expectedAdj())), qfq.get(0).close());
        assertEquals(P_PRIME, qfq.get(5).close()); // 除权日不变
        assertEquals(KlineStore.ADJUST_QFQ, qfq.get(0).adjust());
        // 与纯计算层一致
        var pure = AdjustmentFactorStore.toForwardAdjusted(rawBars(), events());
        assertEquals(pure.get(0).close(), qfq.get(0).close());
    }

    @Test
    void klineStoreAdjustedQuery_qfqStorageReadsDirect() {
        // 存量腾讯 qfq 口径数据 — 双轨过渡：请求 QFQ 直读，不重复计算
        String code = "600002";
        var qfqBars = new ArrayList<KLineBar>();
        for (int i = 1; i <= 5; i++) {
            var d = LocalDate.of(2026, 2, i);
            var c = new BigDecimal("20").add(new BigDecimal(i));
            qfqBars.add(new KlineStore.Bar(d, c, c, c, c, 1000L, BigDecimal.ZERO,
                KlineStore.ADJUST_QFQ));
        }
        klineStore.upsert(qfqBars, code, CN, KlineStore.Period.DAILY, KlineStore.ADJUST_QFQ);
        var out = klineStore.query(code, CN, KlineStore.Period.DAILY,
            LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 5), KlineStore.ADJUST_QFQ);
        assertEquals(scale(qfqBars.get(0).close()), out.get(0).close());
        assertEquals(KlineStore.ADJUST_QFQ, out.get(0).adjust());
    }

    @Test
    void factorEventsRoundTrip() {
        String code = "600003";
        assertEquals(0, factorStore.count(code, CN));
        int n = factorStore.upsert(code, CN, events());
        assertEquals(1, n);
        assertEquals(1, factorStore.count(code, CN));
        var loaded = factorStore.events(code, CN);
        assertEquals(1, loaded.size());
        assertEquals(LocalDate.of(2026, 1, 6), loaded.get(0).exDate());
        assertEquals(0, new BigDecimal("0.5").compareTo(loaded.get(0).dividendPerShare()));
        // 幂等
        factorStore.upsert(code, CN, events());
        assertEquals(1, factorStore.count(code, CN));
    }
}
