package com.jujin.harness.market.store;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KlineStore;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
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
 * <p>集成测试：读本机真实库（~/.free-harness/store/sqlite/freeway.db），库不存在则跳过。
 */
class KlineAdjustConsistencyTest {

    private static final Path DB = Path.of(System.getProperty("user.home"),
        ".free-harness", "store", "sqlite", "freeway.db");

    /** 有分红史（因子 <1）与无分红史（因子恒 1）各取一只，覆盖两条换算分支。 */
    private static final List<String> CODES = List.of("600519", "601398", "300750");

    @Test
    void batchQfqEqualsPerCodeQfq() {
        if (!Files.exists(DB)) return;   // 无库环境跳过（CI 无本机数据）
        var db = open();
        var store = new KlineStore(db, new AdjustmentFactorStore(db));
        LocalDate from = LocalDate.of(2024, 1, 1), to = LocalDate.of(2024, 12, 31);

        var batch = store.batchQuery(Market.CN, KlineStore.Period.DAILY, from, to,
            KlineStore.ADJUST_QFQ);

        for (String code : CODES) {
            List<KLineBar> perCode = store.query(code, Market.CN, KlineStore.Period.DAILY,
                from, to, KlineStore.ADJUST_QFQ);
            List<KLineBar> batched = batch.forCode(code);
            if (perCode.isEmpty()) continue;
            assertEquals(perCode.size(), batched.size(), code + ": 批量与逐股 bar 数应一致");

            for (int i = 0; i < perCode.size(); i++) {
                var a = perCode.get(i);
                var b = batched.get(i);
                assertEquals(a.date(), b.date(), code + " 第" + i + "根日期");
                assertClose(code, "open", a.open(), b.open());
                assertClose(code, "high", a.high(), b.high());
                assertClose(code, "low", a.low(), b.low());
                assertClose(code, "close", a.close(), b.close());
                assertEquals(KlineStore.ADJUST_QFQ, b.adjust(), code + " 口径标记");
            }
        }
        db.close();
    }

    @Test
    void batchQfqIsBelowRawForDividendPayers() {
        if (!Files.exists(DB)) return;
        var db = open();
        var store = new KlineStore(db, new AdjustmentFactorStore(db));
        LocalDate from = LocalDate.of(2022, 1, 1), to = LocalDate.of(2022, 12, 31);

        var raw = store.batchQuery(Market.CN, KlineStore.Period.DAILY, from, to);
        var qfq = store.batchQuery(Market.CN, KlineStore.Period.DAILY, from, to, KlineStore.ADJUST_QFQ);

        int compared = 0, lower = 0;
        for (String code : CODES) {
            var r = raw.forCode(code);
            var q = qfq.forCode(code);
            if (r.isEmpty() || q.isEmpty() || r.get(0).close() == null || q.get(0).close() == null) continue;
            compared++;
            if (q.get(0).close().compareTo(r.get(0).close()) <= 0) lower++;
        }
        assertTrue(compared > 0, "应至少比较一只标的");
        assertEquals(compared, lower, "QFQ 价不得高于 raw 价（因子 = qfq/raw ≤ 1）");
        db.close();
    }

    /** 只读打开真实库（与其他集成测试一致：Database.create + sqlite URL）。 */
    private static com.jujin.freeway.db.Database open() {
        return com.jujin.freeway.db.Database.create(com.jujin.freeway.db.PoolConfig.defaults(
            "jdbc:sqlite:" + DB + "?journal_mode=WAL&busy_timeout=30000", "sa", ""));
    }

    private static void assertClose(String code, String field, BigDecimal a, BigDecimal b) {
        if (a == null && b == null) return;
        assertNotNull(a, code + " " + field + " 逐股为空");
        assertNotNull(b, code + " " + field + " 批量为空");
        assertTrue(a.subtract(b).abs().compareTo(new BigDecimal("0.0002")) <= 0,
            code + " " + field + " 不一致: perCode=" + a + " batch=" + b);
    }
}
