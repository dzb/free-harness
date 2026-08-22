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
 * 复权因子存储与复权计算测试 — 每日因子方案（V2 raw + factor）。
 *
 * <p>算例：raw 收盘 10..14 后除权跳空至 12.2727（10 派 0.5 送 1），
 * 标准前复权 qfq = 历史价 × 0.87662、除权日起 × 1（因子在除权日切换）；
 * factor(t) = qfq(t)/raw(t) 为分段台阶：除权前 0.87662…，除权日起 1。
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
            bars.add(new KlineStore.Bar(d, c, c.add(BigDecimal.ONE), c.subtract(BigDecimal.ONE),
                c, 1000L, BigDecimal.ZERO, KlineStore.ADJUST_NONE));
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
            out.add(new KlineStore.Bar(b.date(), c, c, c, c, b.volume(), BigDecimal.ZERO,
                KlineStore.ADJUST_QFQ));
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
        var adjusted = AdjustmentFactorStore.applyFactors(rawBars(), factors, KlineStore.ADJUST_QFQ);
        assertEquals(10, adjusted.size());
        for (int i = 0; i < 5; i++) {
            assertEquals(qfqBars().get(i).close(), adjusted.get(i).close(),
                "d" + (i + 1) + " 复权价应等于标准 qfq");
            assertEquals(KlineStore.ADJUST_QFQ, adjusted.get(i).adjust());
        }
        for (int i = 5; i < 10; i++) {
            assertEquals(scale(rawBars().get(i).close()), adjusted.get(i).close(),
                "d" + (i + 1) + " 不应被调整");
        }
    }

    @Test
    void applyFactors_noFactorsReturnsOriginal() {
        var out = AdjustmentFactorStore.applyFactors(rawBars(), List.of(), KlineStore.ADJUST_QFQ);
        assertEquals(rawBars(), out);
    }

    @Test
    void applyFactors_emptyInput() {
        assertTrue(AdjustmentFactorStore.applyFactors(List.of(), List.of(), KlineStore.ADJUST_QFQ).isEmpty());
    }

    // ═══════════════════════════════════════════════════════════════
    // 存储集成：raw + 因子表 → KlineStore.query(adjust)
    // ═══════════════════════════════════════════════════════════════

    @Test
    void klineStoreAdjustedQuery_rawStorageWithFactors() {
        String code = "600001";
        klineStore.upsert(rawBars(), code, CN, KlineStore.Period.DAILY, KlineStore.ADJUST_NONE);
        factorStore.upsertFactors(code, CN,
            AdjustmentFactorStore.factorsFromRatio(qfqBars(), rawBars()));

        var from = LocalDate.of(2026, 1, 1);
        var to = LocalDate.of(2026, 1, 10);

        var raw = klineStore.query(code, CN, KlineStore.Period.DAILY, from, to, KlineStore.ADJUST_NONE);
        assertEquals(scale(new BigDecimal("10")), raw.get(0).close());

        var qfq = klineStore.query(code, CN, KlineStore.Period.DAILY, from, to, KlineStore.ADJUST_QFQ);
        assertEquals(scale(new BigDecimal("10").multiply(expectedAdj())), qfq.get(0).close());
        assertEquals(scale(rawBars().get(5).close()), qfq.get(5).close());
        assertEquals(KlineStore.ADJUST_QFQ, qfq.get(0).adjust());
    }

    @Test
    void klineStoreAdjustedQuery_qfqStorageReadsDirect() {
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
        assertEquals(expectedAdj(), loaded.get(0).factor());
        factorStore.upsertFactors(code, CN, factors);
        assertEquals(10, factorStore.count(code, CN));
    }

    // ═══════════════════════════════════════════════════════════════
    // 表结构迁移（V2-B 早期事件流表 → 每日因子表）
    // ═══════════════════════════════════════════════════════════════

    @Test
    void migrateLegacyEventTable_rebuildsDailyFactorSchema() {
        String code = "600004";
        // 模拟 V2-B 早期版本的事件流表结构
        db.execute("DROP TABLE IF EXISTS adjustment_factors");
        db.execute("CREATE TABLE adjustment_factors ("
            + " market CHAR(2), code CHAR(6), ex_date DATE,"
            + " dividend_per_share DECIMAL(12,4), per_share_bonus DECIMAL(12,4),"
            + " PRIMARY KEY (market, code, ex_date))");
        db.execute("INSERT INTO adjustment_factors VALUES ('CN','600004','2026-01-06',0.5,0.1)");

        // 新实例构造 → 检测旧结构 → DROP 重建
        var rebuilt = new AdjustmentFactorStore(db);
        assertEquals(0, rebuilt.count(code, CN)); // 旧数据已清
        // 新结构可正常写入
        var factors = AdjustmentFactorStore.factorsFromRatio(qfqBars(), rawBars());
        int n = rebuilt.upsertFactors(code, CN, factors);
        assertEquals(10, n);
        assertEquals(10, rebuilt.count(code, CN));
        // 幂等：再次构造不重复 DROP（新结构保留数据）
        var again = new AdjustmentFactorStore(db);
        assertEquals(10, again.count(code, CN));
    }
}
