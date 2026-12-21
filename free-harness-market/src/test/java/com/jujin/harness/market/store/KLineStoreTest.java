package com.jujin.harness.market.store;
import com.jujin.harness.market.collector.PeriodKLineDeriver;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * KLineStore 真实 H2 集成测试 — 表创建/迁移、批量写、查询、批量陈旧判断。
 */
class KLineStoreTest {

    private static Database db;
    private static KLineStore store;
    private static AdjustmentFactorStore factors;

    @BeforeAll
    static void setUp() {
        String url = "jdbc:sqlite:" + java.nio.file.Path.of(
            System.getProperty("java.io.tmpdir"), "kline-" + System.nanoTime() + ".db")
            + "?busy_timeout=10000";
        db = Database.create(PoolConfig.defaults(url, "sa", ""));
        factors = new AdjustmentFactorStore(db);
        store = new KLineStore(db, factors);
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    private static KLineStore.Bar bar(LocalDate d) {
        return new KLineStore.Bar(d, new BigDecimal("10"), new BigDecimal("11"),
            new BigDecimal("9.5"), new BigDecimal("10.5"), 1000L, new BigDecimal("1e4"));
    }

    @Test
    void batchUpsertIsIdempotentAndCounts() {
        var bars = new ArrayList<KLineBar>();
        for (int i = 0; i < 500; i++) {
            bars.add(bar(LocalDate.of(2024, 1, 1).plusDays(i)));
        }
        // 含重复日期 → 验证 MERGE 幂等
        bars.add(bar(LocalDate.of(2024, 1, 1)));
        int n = store.upsert(bars, "600519", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        assertEquals(bars.size(), n, "batch upsert 返回尝试写入行数");
        assertEquals(500, store.count("600519", Market.CN, KLineStore.Period.DAILY),
            "重复日期被 MERGE 合并");

        // 重放同一批 → 行数不变
        store.upsert(bars, "600519", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        assertEquals(500, store.count("600519", Market.CN, KLineStore.Period.DAILY));
    }

    @Test
    void queryRangeReturnsOrderedBars() {
        store.upsert(List.of(bar(LocalDate.of(2024, 1, 1)), bar(LocalDate.of(2024, 1, 2))),
            "600000", Market.CN, KLineStore.Period.DAILY);
        var bars = store.query("600000", Market.CN, LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 2));
        assertEquals(2, bars.size());
        assertEquals(LocalDate.of(2024, 1, 1), bars.get(0).date());
        assertEquals(LocalDate.of(2024, 1, 2), bars.get(1).date());
    }

    @Test
    void latestDateAndLatestDatesByCode() {
        store.upsert(List.of(
            bar(LocalDate.of(2024, 6, 1)), bar(LocalDate.of(2024, 6, 2))),
            "000001", Market.CN, KLineStore.Period.DAILY);
        store.upsert(List.of(bar(LocalDate.of(2024, 6, 10))),
            "000002", Market.CN, KLineStore.Period.DAILY);

        assertEquals(LocalDate.of(2024, 6, 2),
            store.latestDate("000001", Market.CN, KLineStore.Period.DAILY).orElseThrow());

        // 批量陈旧判断：只返回 from 之后有数据的代码
        var map = store.latestDatesByCode(Market.CN, KLineStore.Period.DAILY, LocalDate.of(2024, 6, 1));
        assertTrue(map.containsKey("000001"));
        assertTrue(map.containsKey("000002"));
        assertEquals(LocalDate.of(2024, 6, 2), map.get("000001"));
        assertNull(map.get("no-such-code"));
    }

    @Test
    void amountMapCollectsExistingAmounts() {
        store.upsert(List.of(bar(LocalDate.of(2024, 3, 1))), "300001", Market.CN, KLineStore.Period.DAILY);
        var amounts = store.amountMap("300001", Market.CN, KLineStore.Period.DAILY);
        assertEquals(1, amounts.size());
        assertEquals(0, new BigDecimal("1e4").compareTo(amounts.get(LocalDate.of(2024, 3, 1))));
    }

    @Test
    void weeklyAndMonthlyTablesAreDerivable() {
        // 直接写周/月线表（派生由 PeriodKLineDeriver 负责，此处验证表结构可用）
        var w = bar(LocalDate.of(2024, 1, 5));
        store.upsert(List.of(w), "600519", Market.CN, KLineStore.Period.WEEKLY);
        store.upsert(List.of(w), "600519", Market.CN, KLineStore.Period.MONTHLY);
        assertEquals(1, store.count("600519", Market.CN, KLineStore.Period.WEEKLY));
        assertEquals(1, store.count("600519", Market.CN, KLineStore.Period.MONTHLY));
    }

    @Test
    void factorCoverageCountsWindowGapsNotJustFirstFactor() {
        LocalDate start = LocalDate.of(2024, 7, 10);
        // 600030：窗口内有 K 线但完全没有因子 → 旧逻辑只看 first_f 会漏
        store.upsert(List.of(bar(LocalDate.of(2024, 7, 9)), bar(start)),
            "600030", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        // 600031：窗口内逐日因子齐全 → 覆盖
        store.upsert(List.of(bar(LocalDate.of(2024, 7, 9)), bar(start)),
            "600031", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        factors.upsertFactors("600031", Market.CN, List.of(
            new AdjustmentFactorStore.Factor(start.minusDays(460), BigDecimal.ONE),
            new AdjustmentFactorStore.Factor(LocalDate.of(2024, 7, 9), BigDecimal.ONE),
            new AdjustmentFactorStore.Factor(start, BigDecimal.ONE)));
        factors.upsertFactors("600030", Market.CN, List.of(
            new AdjustmentFactorStore.Factor(LocalDate.of(2023, 4, 1), BigDecimal.ONE)));

        var report = store.factorCoverage(start, 460);
        assertTrue(report.missingSample().contains("600030"), "窗口内零因子应报缺口");
        assertFalse(report.missingSample().contains("600031"), "逐日因子齐全不应误报");
    }

    @Test
    void factorCoverageAcceptsIpoAfterLookbackStart() {
        LocalDate start = LocalDate.of(2024, 7, 10);
        LocalDate listed = LocalDate.of(2024, 6, 3);
        // 600032：窗口起点之后上市，上市前既无 K 线也无因子 → 不应误报
        store.upsert(List.of(bar(listed), bar(LocalDate.of(2024, 7, 9)), bar(start)),
            "600032", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        factors.upsertFactors("600032", Market.CN, List.of(
            new AdjustmentFactorStore.Factor(listed, BigDecimal.ONE),
            new AdjustmentFactorStore.Factor(LocalDate.of(2024, 7, 9), BigDecimal.ONE),
            new AdjustmentFactorStore.Factor(start, BigDecimal.ONE)));

        var report = store.factorCoverage(start, 460);
        assertFalse(report.missingSample().contains("600032"),
            "起点后上市的股票应从首个交易日计算因子覆盖");
    }

    @Test
    void storedAdjustMismatchUsesDedicatedIntegrityException() {
        String code = "601288";
        store.upsert(List.of(bar(LocalDate.of(2024, 5, 6))), code, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        assertThrows(KLineStore.AdjustmentMismatchException.class,
            () -> store.query(code, Market.CN, KLineStore.Period.DAILY,
                LocalDate.of(2024, 5, 6), LocalDate.of(2024, 5, 7), KLineStore.ADJUST_HFQ));
    }

    @Test
    void missingFactorUsesDedicatedCoverageException() {
        String code = "601398";
        store.upsert(List.of(bar(LocalDate.of(2024, 4, 1))), code, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        assertThrows(KLineStore.FactorCoverageException.class,
            () -> store.query(code, Market.CN, KLineStore.Period.DAILY,
                LocalDate.of(2024, 4, 1), LocalDate.of(2024, 4, 2), KLineStore.ADJUST_QFQ));
    }

    @Test
    void adjustedBatchCarriesFactorAcrossWindowGap() {
        String code = "600036";
        store.upsert(List.of(bar(LocalDate.of(2024, 2, 10)),
            bar(LocalDate.of(2024, 2, 11))), code, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        // 因子只在本批起点之前（模拟上一批末尾），本批首行没有 factor join
        factors.upsertFactors(code, Market.CN, List.of(
            new AdjustmentFactorStore.Factor(LocalDate.of(2024, 2, 9),
                new BigDecimal("2"))));

        var batch = store.batchQuery(Market.CN, KLineStore.Period.DAILY,
            LocalDate.of(2024, 2, 10), LocalDate.of(2024, 2, 11), KLineStore.ADJUST_QFQ);
        assertTrue(batch.codes().contains(code), "前一批末尾因子应续接到本批");
        var bars = batch.forCode(code);
        assertEquals(2, bars.size());
        assertEquals(0, new BigDecimal("21").compareTo(bars.get(0).close()),
            "raw 10.5 × carry factor 2 = 21");
    }

    @Test
    void adjustedBatchExcludesStoredQfqRows() {
        String code = "002919";
        var raw = new ArrayList<KLineBar>();
        for (int i = 1; i <= 5; i++) {
            raw.add(bar(LocalDate.of(2024, 1, i)));
        }
        store.upsert(raw, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        // 历史脏行：同一代码存在 QFQ 存量行；批量复权绝不能把它再乘一次因子
        store.upsert(List.of(bar(LocalDate.of(2024, 1, 6))), code, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        factors.upsertFactors(code, Market.CN, List.of(
            new AdjustmentFactorStore.Factor(LocalDate.of(2024, 1, 1),
                new BigDecimal("2"))));

        var batch = store.batchQuery(Market.CN, KLineStore.Period.DAILY,
            LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 10), KLineStore.ADJUST_QFQ);
        assertFalse(batch.codes().contains(code),
            "含 QFQ 存量行的代码必须整只剔除，不能二次复权");
    }

    @Test
    void queryReturnsAdjustColumn() {
        store.upsert(List.of(bar(LocalDate.of(2024, 2, 1))),
            "000006", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        var bars = store.query("000006", Market.CN, KLineStore.Period.DAILY,
            LocalDate.of(2024, 2, 1), LocalDate.of(2024, 2, 2));
        assertEquals(1, bars.size());
        assertEquals(KLineStore.ADJUST_QFQ, bars.get(0).adjust(), "query 应携带复权口径");
    }

    @Test
    void upsertOverwriteTracksAdjust() {
        // 默认 NONE
        store.upsert(List.of(bar(LocalDate.of(2024, 2, 10))),
            "000007", Market.CN, KLineStore.Period.DAILY);
        // 同 (market, code, date) 换 QFQ 覆盖 → adjust 随 MERGE 更新为 QFQ
        store.upsert(List.of(bar(LocalDate.of(2024, 2, 10))),
            "000007", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        var bars = store.query("000007", Market.CN, KLineStore.Period.DAILY,
            LocalDate.of(2024, 2, 10), LocalDate.of(2024, 2, 10));
        assertEquals(KLineStore.ADJUST_QFQ, bars.get(0).adjust());
    }

    @Test
    void adjustIsBoundParameterNotInterpolated() {
        // 恶意 adjust 只能作为字面量存储，不能注入 SQL（参数化绑定）。
        // adjust 列 VARCHAR(4)，用恰好的 4 字符注入串：若字符串内插会变成 'QFQ''）语法错误
        String evil = "QFQ'";
        store.upsert(List.of(bar(LocalDate.of(2024, 2, 20))),
            "000005", Market.CN, KLineStore.Period.DAILY, evil);
        var bars = store.query("000005", Market.CN, KLineStore.Period.DAILY,
            LocalDate.of(2024, 2, 20), LocalDate.of(2024, 2, 20));
        assertEquals(1, bars.size(), "表应仍存在且行可读");
        assertEquals(evil, bars.get(0).adjust(), "注入串按字面量存取");
        // 复合索引未破坏既有读写
        assertEquals(1, store.count("000005", Market.CN, KLineStore.Period.DAILY));
    }

    @Test
    void batchQueryCarriesAdjust() {
        store.upsert(List.of(bar(LocalDate.of(2024, 3, 5))),
            "000004", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        var batch = store.batchQuery(Market.CN, KLineStore.Period.DAILY,
            LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 10));
        var bars = batch.forCode("000004");
        assertEquals(1, bars.size());
        assertEquals(KLineStore.ADJUST_QFQ, bars.get(0).adjust());
    }

    @Test
    void invalidOhlcBarsAreRejected() {
        var invalid = new KLineStore.Bar(LocalDate.of(2024, 4, 1),
            new BigDecimal("10"), new BigDecimal("9"), new BigDecimal("10"),
            new BigDecimal("10.5"), 1000L, new BigDecimal("1e4"));
        assertFalse(KLineStore.isValidBar(invalid));
        assertEquals(0, store.upsert(List.of(invalid), "000003", Market.CN,
            KLineStore.Period.DAILY));
        assertTrue(store.query("000003", Market.CN, LocalDate.of(2024, 4, 1),
            LocalDate.of(2024, 4, 1)).isEmpty());
    }

    @Test
    void mixedAdjustRowsAreExcludedFromConsumers() {
        store.upsert(List.of(bar(LocalDate.of(2024, 5, 1))), "000008", Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        store.upsert(List.of(bar(LocalDate.of(2024, 5, 2))), "000008", Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        assertTrue(store.query("000008", Market.CN, KLineStore.Period.DAILY,
            LocalDate.of(2024, 5, 1), LocalDate.of(2024, 5, 2)).isEmpty());
    }

    @Test
    void coverageLedgerTracksWrites() {
        var bars = new ArrayList<KLineBar>();
        for (int i = 0; i < 5; i++) {
            bars.add(bar(LocalDate.of(2026, 3, 2 + i)));
        }
        store.upsert(bars, "600123", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        var rows = store.coverageRows(Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        var c = rows.stream().filter(r -> r.code().equals("600123")).findFirst();
        assertTrue(c.isPresent(), "upsert 后应有 coverage 行");
        assertEquals(LocalDate.of(2026, 3, 2), c.get().firstDate());
        assertEquals(LocalDate.of(2026, 3, 6), c.get().lastDate());
        assertEquals(5, c.get().bars());

        // 落后清单：last_date 早于 asOf 时列出
        var missing = store.coverageMissingBefore(Market.CN, KLineStore.Period.DAILY, LocalDate.of(2026, 4, 1));
        assertTrue(missing.stream().anyMatch(r -> r.code().equals("600123")));

        // 删除 → 该 period coverage 移除
        store.deleteCode("600123", Market.CN, KLineStore.Period.DAILY);
        var after = store.coverageRows(Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        assertTrue(after.stream().noneMatch(r -> r.code().equals("600123")), "删除后 coverage 行应移除");
    }
    @Test
    void legacyCoverageTableDropsAdjustDimension() {
        String url = "jdbc:sqlite:" + java.nio.file.Path.of(
            System.getProperty("java.io.tmpdir"), "kline-covmig-" + System.nanoTime() + ".db")
            + "?busy_timeout=10000";
        try (Database legacy = Database.create(PoolConfig.defaults(url, "sa", ""))) {
            // 旧版 data_coverage：主键含 adjust 维度（恒为 NONE）
            legacy.execute("CREATE TABLE data_coverage (\n"
                + " market CHAR(2) NOT NULL, code CHAR(6) NOT NULL,\n"
                + " period VARCHAR(8) NOT NULL, adjust VARCHAR(4) NOT NULL DEFAULT 'NONE',\n"
                + " first_date DATE, last_date DATE, bars INT,\n"
                + " factor_first_date DATE, factor_last_date DATE,\n"
                + " factor_version BIGINT DEFAULT 0,\n"
                + " updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,\n"
                + " PRIMARY KEY (market, code, period, adjust))");
            legacy.execute("INSERT INTO data_coverage"
                + " (market, code, period, adjust, first_date, last_date, bars, factor_version)"
                + " VALUES ('CN', '600519', 'DAILY', 'NONE', '2024-01-02', '2024-01-05', 4, 3)");

            var migrated = new KLineStore(legacy, new AdjustmentFactorStore(legacy));
            var covCols = legacy.query("PRAGMA table_info(data_coverage)").list(Row.class)
                .stream().map(r -> r.asString("name")).toList();
            assertFalse(covCols.contains("adjust"), "旧库账本应移除 adjust 列");
            assertFalse(covCols.contains("factor_first_date"),
                "data_coverage 不应再含因子账本列");
            assertFalse(covCols.contains("factor_version"));
            var factorRow = legacy.query("SELECT code, factor_version FROM factor_coverage"
                + " WHERE code = '600519'").one(Row.class).orElseThrow();
            assertEquals(3, factorRow.asLong("factor_version"),
                "旧库因子账本行应迁入 factor_coverage");
            var row = migrated.coverageRow("600519", Market.CN, KLineStore.Period.DAILY,
                KLineStore.ADJUST_NONE).orElseThrow();
            assertEquals(LocalDate.of(2024, 1, 2), row.firstDate());
            assertEquals(LocalDate.of(2024, 1, 5), row.lastDate());
            assertEquals(4, row.bars());
            assertEquals(3, row.factorVersion());
        }
    }

    @Test
    void factorFirstThenPriceKeepsCoverageBoundary() {
        String code = "601998";
        var d1 = LocalDate.of(2026, 3, 2);
        var d2 = LocalDate.of(2026, 3, 3);
        // 先写因子（覆盖行尚不存在），再写价格：最终边界/版本应一致
        factors.upsertFactors(code, Market.CN, List.of(
            new AdjustmentFactorStore.Factor(d1, BigDecimal.ONE)));
        store.upsert(List.of(bar(d1), bar(d2)), code, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);

        var c = coverage(code);
        assertEquals(d1, c.factorFirstDate());
        assertEquals(d1, c.factorLastDate());
        assertEquals(1, c.factorVersion(), "先因子后价格不应重置版本");
        assertEquals(d2, c.lastDate());
    }

    @Test
    void priceWritesDoNotClearFactorCoverage() {
        String code = "601999";
        var d1 = LocalDate.of(2026, 3, 2);
        var d2 = LocalDate.of(2026, 3, 3);
        store.upsert(List.of(bar(d1)), code, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        factors.upsertFactors(code, Market.CN, List.of(
            new AdjustmentFactorStore.Factor(d1, BigDecimal.ONE)));

        var before = coverage(code);
        assertEquals(d1, before.factorFirstDate());
        assertEquals(d1, before.factorLastDate());
        assertEquals(1, before.factorVersion());

        // 普通未复权日线写入只应更新价格列
        store.upsert(List.of(bar(d2)), code, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        var after = coverage(code);
        assertEquals(d2, after.lastDate());
        assertEquals(d1, after.factorFirstDate(), "价格写入不得清空因子起点");
        assertEquals(d1, after.factorLastDate(), "价格写入不得清空因子终点");
        assertEquals(1, after.factorVersion(), "价格写入不得清零因子版本");

        // 全量重建从两张事实表计算，保留并递增版本
        store.rebuildCoverage(Market.CN, KLineStore.Period.DAILY);
        var rebuilt = coverage(code);
        assertEquals(d1, rebuilt.factorFirstDate());
        assertEquals(d1, rebuilt.factorLastDate());
        assertTrue(rebuilt.factorVersion() > after.factorVersion(),
            "全量重建应保留并推进因子版本");
    }

    private static KLineStore.CoverageRow coverage(String code) {
        return store.coverageRows(Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE)
            .stream().filter(r -> code.equals(r.code())).findFirst().orElseThrow();
    }

    @Test
    void staleCoverageCount_usesLedgerLastDate() {
        String code = "601857";
        var bars = new ArrayList<KLineBar>();
        for (int i = 0; i < 30; i++) bars.add(bar(LocalDate.of(2026, 8, 1).plusDays(i)));
        store.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        LocalDate lastBar = LocalDate.of(2026, 8, 30);
        int laggedBeyond = store.staleCoverageCount(Market.CN, KLineStore.Period.DAILY, lastBar.plusDays(1));
        int laggedAt = store.staleCoverageCount(Market.CN, KLineStore.Period.DAILY, lastBar);
        assertTrue(laggedBeyond > laggedAt, "probe 晚一天时该码计入滞后集");
        assertEquals(laggedBeyond - laggedAt, 1, "该码恰在 last_date 处进出滞后集(账本驱动, 非 max 日期)");
    }


    @Test
    void replaceRangeReplacesWindowKeepsOutside() {
        // 轮次 3 M1：replaceRange（周/月线派生写入路径）事务语义——窗口内旧数据
        // 被新批替换、窗口外行保留、单事务无"已删未插"空窗
        store.upsert(java.util.List.of(bar(LocalDate.of(2024, 1, 1)),
            bar(LocalDate.of(2024, 1, 2)), bar(LocalDate.of(2024, 1, 3))),
            "600519", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        // 窗口 [1/2, 1/3] 替换为新值（1/1 窗口外保留）
        int n = store.replaceRange(
            java.util.List.of(bar(LocalDate.of(2024, 1, 2)), bar(LocalDate.of(2024, 1, 3))),
            "600519", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE,
            LocalDate.of(2024, 1, 2), LocalDate.of(2024, 1, 3));
        assertEquals(2, n);
        assertEquals(3, store.count("600519", Market.CN, KLineStore.Period.DAILY),
            "窗口外 1/1 保留 + 窗口内 2 行");
        // 空批不删旧数据
        int n2 = store.replaceRange(java.util.List.of(),
            "600519", Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE,
            LocalDate.of(2024, 1, 2), LocalDate.of(2024, 1, 3));
        assertEquals(0, n2);
        assertEquals(3, store.count("600519", Market.CN, KLineStore.Period.DAILY));
    }

    @Test
    void batchQuery_fillsInteriorFactorGapAndExcludesLeadingGap() {
        var d1 = LocalDate.of(2026, 4, 1);
        var d2 = LocalDate.of(2026, 4, 2);
        var d3 = LocalDate.of(2026, 4, 3);
        store.upsert(List.of(bar(d1), bar(d2), bar(d3)), "600101", Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
        store.upsert(List.of(bar(d1), bar(d2)), "600102", Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);

        var factorStore = new AdjustmentFactorStore(db);
        factorStore.upsertFactors("600101", Market.CN, List.of(
            new AdjustmentFactorStore.Factor(d1, new BigDecimal("0.5")),
            new AdjustmentFactorStore.Factor(d3, BigDecimal.ONE)));
        // 600102 只有 d2 的因子 → 窗口首段无前置因子，整只剔除（不得用 1 或未来因子混口径）
        factorStore.upsertFactors("600102", Market.CN, List.of(
            new AdjustmentFactorStore.Factor(d2, BigDecimal.ONE)));

        var batch = store.batchQuery(Market.CN, KLineStore.Period.DAILY, d1, d3,
            KLineStore.ADJUST_QFQ);
        assertEquals(3, batch.forCode("600101").size(), "中间缺日应与逐股路径一致地补齐");
        assertEquals(0, new BigDecimal("5.25").compareTo(batch.forCode("600101").get(1).close()),
            "d2 沿用最近因子 0.5 → 10.5×0.5");
        assertTrue(batch.forCode("600102").isEmpty(), "首段缺因子的代码必须整只剔除");
    }

    @Test
    void batchQuery_rawPathStaysUnadjusted() {
        var d = LocalDate.of(2026, 5, 6);
        store.upsert(List.of(bar(d)), "600103", Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_NONE);
        var batch = store.batchQuery(Market.CN, KLineStore.Period.DAILY, d, d);
        assertEquals(1, batch.forCode("600103").size());
        assertEquals(KLineStore.ADJUST_NONE, batch.forCode("600103").get(0).adjust());
    }
}
