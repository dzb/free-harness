package com.jujin.harness.market.store;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.freeway.db.Database;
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
 * 复权因子存储与复权计算测试 — 每日因子方案（V2 raw + factor）。
 *
 * <p>算例：raw 收盘 10..14 后除权跳空至 12.2727（10 派 0.5 送 1），
 * 标准前复权 qfq = 历史价 × 0.87662、除权日起 × 1（因子在除权日切换）；
 * factor(t) = qfq(t)/raw(t) 为分段台阶：除权前 0.87662…，除权日起 1。
 */
class AdjustmentFactorStoreTest {

    private static Database db;
    private static AdjustmentFactorStore factorStore;
    private static KLineStore klineStore;

    private static final Market CN = Market.CN;

    @BeforeAll
    static void setUp() {
        String url = "jdbc:sqlite:" + java.nio.file.Path.of(
            System.getProperty("java.io.tmpdir"), "factor-" + System.nanoTime() + ".db")
            + "?busy_timeout=10000";
        db = Database.create(PoolConfig.defaults(url, "sa", ""));
        factorStore = new AdjustmentFactorStore(db);
        klineStore = new KLineStore(db, factorStore);
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    /** 除权参考价：(14 − 0.5) / 1.1。 */
    private static final BigDecimal P_PRIME =
        new BigDecimal("13.5").divide(new BigDecimal("1.1"), 4, RoundingMode.HALF_UP);

    /** 事件系数 adj = P'/14（测试算例 qfqBars 按 4 位小数构造，故因子为 4 位舍入值）。 */
    private static BigDecimal expectedAdj() {
        return new BigDecimal("0.87660000");
    }

    /** raw 序列：d1..d5 = 10..14，d6 = 除权跳空价 P'，d7..d10 = 13..16。 */
    private static List<KLineBar> rawBars() {
        var bars = new ArrayList<KLineBar>();
        for (int i = 1; i <= 10; i++) {
            var d = LocalDate.of(2026, 1, i);
            BigDecimal c = i <= 5
                ? new BigDecimal("9").add(new BigDecimal(i))
                : (i == 6 ? P_PRIME : new BigDecimal("11").add(new BigDecimal(i)));
            bars.add(new KLineStore.Bar(d, c, c.add(BigDecimal.ONE), c.subtract(BigDecimal.ONE),
                c, 1000L, BigDecimal.ZERO, KLineStore.ADJUST_NONE));
        }
        return bars;
    }

    /** 标准 qfq 序列：除权前 × adj，除权日（d6）起 × 1（factor 在除权日切换）。 */
    private static List<KLineBar> qfqBars() {
        BigDecimal adj = expectedAdj();
        var out = new ArrayList<KLineBar>();
        for (var b : rawBars()) {
            BigDecimal c = b.date().isBefore(LocalDate.of(2026, 1, 6))
                ? scale(b.close().multiply(adj)) : b.close();
            out.add(new KLineStore.Bar(b.date(), c, c, c, c, b.volume(), BigDecimal.ZERO,
                KLineStore.ADJUST_QFQ));
        }
        return out;
    }

    private static BigDecimal scale(BigDecimal v) {
        return v.setScale(4, RoundingMode.HALF_UP);
    }

    // ═══════════════════════════════════════════════════════════════
    // 因子生成与计算（纯函数）
    // ═══════════════════════════════════════════════════════════════

    @Test
    void factorsFromRatio_producesStepFunction() {
        var factors = AdjustmentFactorStore.factorsFromRatio(qfqBars(), rawBars());
        assertEquals(10, factors.size());
        BigDecimal adj = expectedAdj();
        for (int i = 0; i < 5; i++) {
            assertEquals(adj, factors.get(i).factor(), "d" + (i + 1) + " 因子应为 adj");
        }
        for (int i = 5; i < 10; i++) {
            assertEquals(0, BigDecimal.ONE.compareTo(factors.get(i).factor()),
                "d" + (i + 1) + " 因子应为 1");
        }
    }

    @Test
    void applyFactors_multipliesRaw() {
        var factors = AdjustmentFactorStore.factorsFromRatio(qfqBars(), rawBars());
        var adjusted = AdjustmentFactorStore.applyFactors(rawBars(), factors, KLineStore.ADJUST_QFQ);
        assertEquals(10, adjusted.size());
        for (int i = 0; i < 5; i++) {
            assertEquals(qfqBars().get(i).close(), adjusted.get(i).close(),
                "d" + (i + 1) + " 复权价应等于标准 qfq");
            assertEquals(KLineStore.ADJUST_QFQ, adjusted.get(i).adjust());
        }
        for (int i = 5; i < 10; i++) {
            assertEquals(scale(rawBars().get(i).close()), adjusted.get(i).close(),
                "d" + (i + 1) + " 不应被调整");
        }
    }

    @Test
    void applyFactors_noFactorsThrowsInsteadOfReturningRaw() {
        assertThrows(IllegalStateException.class,
            () -> AdjustmentFactorStore.applyFactors(rawBars(), List.of(), KLineStore.ADJUST_QFQ),
            "无因子时绝不能把 raw 当 QFQ 返回");
    }

    @Test
    void applyFactors_fillsInteriorGapWithLastKnownFactorButRejectsLeadingGap() {
        var bars = rawBars().subList(0, 3);
        var factors = List.of(
            new AdjustmentFactorStore.Factor(bars.get(0).date(), new BigDecimal("1")),
            new AdjustmentFactorStore.Factor(bars.get(2).date(), new BigDecimal("0.5")));
        var out = AdjustmentFactorStore.applyFactors(bars, factors, KLineStore.ADJUST_QFQ);
        assertEquals(scale(bars.get(1).close()), out.get(1).close(),
            "中间缺日应沿用最近已知因子（因子 1）");
        assertEquals(scale(bars.get(2).close().multiply(new BigDecimal("0.5"))),
            out.get(2).close(), "有因子日按因子缩放");

        var onlyLater = List.of(
            new AdjustmentFactorStore.Factor(bars.get(1).date(), BigDecimal.ONE));
        assertThrows(IllegalStateException.class,
            () -> AdjustmentFactorStore.applyFactors(bars, onlyLater, KLineStore.ADJUST_QFQ),
            "窗口首段没有前置因子时必须失败，不能拿之后的因子倒推");
    }

    @Test
    void applyFactors_emptyInput() {
        assertTrue(AdjustmentFactorStore.applyFactors(List.of(), List.of(), KLineStore.ADJUST_QFQ).isEmpty());
    }

    // ═══════════════════════════════════════════════════════════════
    // 存储集成：raw + 因子表 → KLineStore.query(adjust)
    // ═══════════════════════════════════════════════════════════════

    @Test
    void klineStoreAdjustedQuery_rawStorageWithFactors() {
        String code = "600001";
        klineStore.upsert(rawBars(), code, CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        factorStore.upsertFactors(code, CN,
            AdjustmentFactorStore.factorsFromRatio(qfqBars(), rawBars()));

        var from = LocalDate.of(2026, 1, 1);
        var to = LocalDate.of(2026, 1, 10);

        var raw = klineStore.query(code, CN, KLineStore.Period.DAILY, from, to, KLineStore.ADJUST_NONE);
        assertEquals(0, new BigDecimal("10").compareTo(raw.get(0).close()));

        var qfq = klineStore.query(code, CN, KLineStore.Period.DAILY, from, to, KLineStore.ADJUST_QFQ);
        assertEquals(0, new BigDecimal("10").multiply(expectedAdj()).compareTo(qfq.get(0).close()));
        assertEquals(0, rawBars().get(5).close().compareTo(qfq.get(5).close()));
        assertEquals(KLineStore.ADJUST_QFQ, qfq.get(0).adjust());
    }

    @Test
    void klineStoreAdjustedQuery_qfqStorageReadsDirect() {
        String code = "600002";
        var qfqBars = new ArrayList<KLineBar>();
        for (int i = 1; i <= 5; i++) {
            var d = LocalDate.of(2026, 2, i);
            var c = new BigDecimal("20").add(new BigDecimal(i));
            qfqBars.add(new KLineStore.Bar(d, c, c, c, c, 1000L, BigDecimal.ZERO,
                KLineStore.ADJUST_QFQ));
        }
        klineStore.upsert(qfqBars, code, CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        var out = klineStore.query(code, CN, KLineStore.Period.DAILY,
            LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 5), KLineStore.ADJUST_QFQ);
        assertEquals(0, qfqBars.get(0).close().compareTo(out.get(0).close()));
        assertEquals(KLineStore.ADJUST_QFQ, out.get(0).adjust());
    }

    @Test
    void klineStoreAdjustedQuery_rejectsStoredQfqWhenHfqRequested() {
        String code = "600004";
        var qfqBars = List.of(
            new KLineStore.Bar(LocalDate.of(2026, 3, 2),
                new BigDecimal("20"), new BigDecimal("20"), new BigDecimal("20"),
                new BigDecimal("20"), 100L, BigDecimal.ZERO, KLineStore.ADJUST_QFQ));
        klineStore.upsert(qfqBars, code, CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);

        assertThrows(IllegalStateException.class, () -> klineStore.query(code, CN,
            KLineStore.Period.DAILY, LocalDate.of(2026, 3, 1), LocalDate.of(2026, 3, 5),
            KLineStore.ADJUST_HFQ), "存量 QFQ 不得冒充 HFQ 返回");
    }

    @Test
    void klineStoreAdjustedQuery_throwsWhenRawHasNoFactors() {
        String code = "600005";
        klineStore.upsert(rawBars(), code, CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);

        assertThrows(IllegalStateException.class, () -> klineStore.query(code, CN,
            KLineStore.Period.DAILY, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 10),
            KLineStore.ADJUST_QFQ), "无因子时禁止返回 raw 冒充 QFQ");
    }

    @Test
    void factorRoundTrip() {
        String code = "600003";
        assertEquals(0, factorStore.count(code, CN));
        var factors = AdjustmentFactorStore.factorsFromRatio(qfqBars(), rawBars());
        int n = factorStore.upsertFactors(code, CN, factors);
        assertEquals(10, n);
        assertEquals(10, factorStore.count(code, CN));
        var loaded = factorStore.factors(code, CN);
        assertEquals(10, loaded.size());
        assertEquals(LocalDate.of(2026, 1, 1), loaded.get(0).tradeDate());
        assertEquals(0, expectedAdj().compareTo(loaded.get(0).factor()));
        factorStore.upsertFactors(code, CN, factors);
        assertEquals(10, factorStore.count(code, CN));
    }

    @Test
    void applyFactors_hfqAnchorsAtEarliestFactor() {
        // 审计 1.3：HFQ 旧实现返回 QFQ 值打 HFQ 标签（差一个常数标量）。
        // 真后复权 = raw × factor(t) / factor(t0)，锚定最早因子日 — 锚点日 HFQ == raw。
        var d1 = LocalDate.of(2026, 1, 2);
        var d2 = LocalDate.of(2026, 1, 5);
        var bars = List.of(
            new KLineStore.Bar(d1, new BigDecimal("10"), new BigDecimal("10"),
                new BigDecimal("10"), new BigDecimal("10"), 100L, BigDecimal.ZERO),
            new KLineStore.Bar(d2, new BigDecimal("20"), new BigDecimal("20"),
                new BigDecimal("20"), new BigDecimal("20"), 100L, BigDecimal.ZERO));
        var factors = List.of(
            new AdjustmentFactorStore.Factor(d1, new BigDecimal("0.5")),
            new AdjustmentFactorStore.Factor(d2, BigDecimal.ONE));

        var qfq = AdjustmentFactorStore.applyFactors(bars, factors, KLineStore.ADJUST_QFQ);
        assertEquals(0, new BigDecimal("5").compareTo(qfq.get(0).close()), "QFQ: 10×0.5");
        assertEquals(0, new BigDecimal("20").compareTo(qfq.get(1).close()), "QFQ: 20×1");

        var hfq = AdjustmentFactorStore.applyFactors(bars, factors, KLineStore.ADJUST_HFQ);
        assertEquals(0, new BigDecimal("10").compareTo(hfq.get(0).close()), "HFQ 锚点日 = raw");
        assertEquals(0, new BigDecimal("40").compareTo(hfq.get(1).close()), "HFQ: 20×1/0.5");
        assertEquals(KLineStore.ADJUST_HFQ, hfq.get(1).adjust());
    }

    @Test
    void factorReadsAndAnchorsIgnoreNonPositiveRows() {
        String code = "ZEROF";
        var d1 = LocalDate.of(2030, 1, 2);
        var d2 = LocalDate.of(2030, 1, 3);
        var d3 = LocalDate.of(2030, 1, 4);
        factorStore.upsertFactors(code, CN, List.of(
            new AdjustmentFactorStore.Factor(d1, BigDecimal.ONE),
            new AdjustmentFactorStore.Factor(d2, BigDecimal.ZERO),
            new AdjustmentFactorStore.Factor(d3, new BigDecimal("-1"))));

        assertEquals(List.of(new AdjustmentFactorStore.Factor(d1, BigDecimal.ONE)),
            factorStore.factors(code, CN), "factor<=0 rows must not leak into factors()");
        assertEquals(0, BigDecimal.ONE.compareTo(klineStore.anchorFactors(CN, d3).get(code)),
            "latest positive factor must still anchor when a newer invalid row exists");
    }
}