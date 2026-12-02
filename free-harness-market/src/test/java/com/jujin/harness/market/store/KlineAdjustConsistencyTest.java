package com.jujin.harness.market.store;

import com.jujin.harness.testkit.TestDbs;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.freeway.db.Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 复权口径一致性 — 批量查询与逐股查询必须给出同一组价格（2026-11-01 回归）。
 *
 * <p>背景：`BatchFactorPipeline` 曾用 {@code batchQuery} 直读原始价（NONE），
 * 而 `FactorEngine` 走 {@code query(..., QFQ)} 套因子表。同一策略在两条流水线上算出
 * 不同因子、不同排名（实测同一配置 2024-01~2026-10：QFQ 路径 +49.42% vs raw 路径 +1.72%）。
 * 本测试把"两条入口同口径"钉成不变量；任何一侧回退都会在这里先红。
 *
 * <p>2026-12 起改为 hermetic：@TempDir 自造 raw + 因子，不再读本机 legacy 库
 * （旧实现库不存在时静默 return，CI 上实际零保护）。
 */
class KlineAdjustConsistencyTest {

    private static final List<String> CODES = List.of("600519", "601398", "300750");
    private static final LocalDate FROM = LocalDate.of(2026, 1, 5);
    private static final LocalDate TO = LocalDate.of(2026, 1, 16);

    @TempDir
    Path dir;

    private Database db;
    private KLineStore store;
    private AdjustmentFactorStore factorStore;

    @BeforeEach
    void setUp() {
        db = TestDbs.tempSqlite(dir);
        factorStore = new AdjustmentFactorStore(db);
        store = new KLineStore(db, factorStore);
        for (String code : CODES) {
            var bars = new ArrayList<KLineBar>();
            var factors = new ArrayList<AdjustmentFactorStore.Factor>();
            for (int i = 0; i < 10; i++) {
                LocalDate d = FROM.plusDays(i);
                BigDecimal close = new BigDecimal("10").add(new BigDecimal(i));
                bars.add(new KLineStore.Bar(d, close, close.add(BigDecimal.ONE),
                    close.subtract(BigDecimal.ONE), close, 1000L, BigDecimal.TEN));
                // 前 5 天有除权因子 0.8，后 5 天因子 1 —— 覆盖两条换算分支
                factors.add(new AdjustmentFactorStore.Factor(d,
                    i < 5 ? new BigDecimal("0.8") : BigDecimal.ONE));
            }
            store.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
            factorStore.upsertFactors(code, Market.CN, factors);
        }
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
    }

    @Test
    void batchQfqEqualsPerCodeQfq() {
        var batch = store.batchQuery(Market.CN, KLineStore.Period.DAILY, FROM, TO,
            KLineStore.ADJUST_QFQ);

        for (String code : CODES) {
            List<KLineBar> perCode = store.query(code, Market.CN, KLineStore.Period.DAILY,
                FROM, TO, KLineStore.ADJUST_QFQ);
            List<KLineBar> batched = batch.forCode(code);
            assertFalse(perCode.isEmpty(), code + " 应有逐股结果");
            assertEquals(perCode.size(), batched.size(), code + ": 批量与逐股 bar 数应一致");

            for (int i = 0; i < perCode.size(); i++) {
                var a = perCode.get(i);
                var b = batched.get(i);
                assertEquals(a.date(), b.date(), code + " 第" + i + "根日期");
                assertClose(code, "open", a.open(), b.open());
                assertClose(code, "high", a.high(), b.high());
                assertClose(code, "low", a.low(), b.low());
                assertClose(code, "close", a.close(), b.close());
                assertEquals(KLineStore.ADJUST_QFQ, b.adjust(), code + " 口径标记");
            }
        }
    }

    @Test
    void batchQfqIsBelowRawForDividendPayers() {
        var raw = store.batchQuery(Market.CN, KLineStore.Period.DAILY, FROM, TO);
        var qfq = store.batchQuery(Market.CN, KLineStore.Period.DAILY, FROM, TO,
            KLineStore.ADJUST_QFQ);

        for (String code : CODES) {
            var r = raw.forCode(code);
            var q = qfq.forCode(code);
            assertFalse(r.isEmpty(), code + " raw 应有结果");
            assertFalse(q.isEmpty(), code + " qfq 应有结果");
            assertTrue(q.get(0).close().compareTo(r.get(0).close()) <= 0,
                code + ": QFQ 价不得高于 raw 价（因子 ≤ 1）");
        }
    }

    private static void assertClose(String code, String field, BigDecimal a, BigDecimal b) {
        if (a == null && b == null) return;
        assertNotNull(a, code + " " + field + " 逐股为空");
        assertNotNull(b, code + " " + field + " 批量为空");
        assertTrue(a.subtract(b).abs().compareTo(new BigDecimal("0.0002")) <= 0,
            code + " " + field + " 不一致: perCode=" + a + " batch=" + b);
    }
}
