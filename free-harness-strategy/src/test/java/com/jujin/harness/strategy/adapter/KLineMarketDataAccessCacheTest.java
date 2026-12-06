package com.jujin.harness.strategy.adapter;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** B6：同一天的基准查询只读一次宽窗口，前后交易日复用。 */
class KLineMarketDataAccessCacheTest {

    @TempDir
    Path dir;

    @Test
    void consecutiveBenchmarkDatesReuseOneWindow() {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("idx.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var indexStore = new IndexKLineStore(db);
            var bars = new ArrayList<KLineBar>();
            var start = LocalDate.of(2025, 1, 2);
            for (int i = 0; i < 60; i++) {
                var d = start.plusDays(i);
                bars.add(new IndexKLineStore.Bar(d, bd(100 + i), bd(101 + i),
                    bd(99 + i), bd(100 + i), 1000));
            }
            indexStore.upsert("SH000905", bars);

            var access = new KLineMarketDataAccess(null, indexStore, null, null, "SH000905");
            assertEquals("SH000905", access.snapshotBenchmarkCode());
            var d = start.plusDays(40);
            assertTrue(access.benchmarkClose("SH000905", d).isPresent());
            assertTrue(access.benchmarkClose("SH000905", d.minusDays(1)).isPresent());
            assertEquals(1, access.benchmarkWindowQueries(),
                "同一交易日及前一日应复用同一窗口");
            assertTrue(access.benchmarkWindowRows() > 0, "应记录窗口返回行数");

            assertTrue(access.benchmarkClose("SH000905", d.plusDays(1)).isPresent());
            assertEquals(2, access.benchmarkWindowQueries(), "新交易日才重新取窗口");
        } finally {
            db.close();
        }
    }

    @Test
    void sparseIndexHistoryUsesLookbackNotRowCount() {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("sparse.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var indexStore = new IndexKLineStore(db);
            // 周五 100、周一 110；周日查询应回溯到周五，不能因只有 2 行而截断
            var friday = LocalDate.of(2025, 3, 7);
            var monday = LocalDate.of(2025, 3, 10);
            indexStore.upsert("SH000905", List.of(
                new IndexKLineStore.Bar(friday, bd(100), bd(100), bd(100), bd(100), 1000),
                new IndexKLineStore.Bar(monday, bd(110), bd(110), bd(110), bd(110), 1000)));
            var access = new KLineMarketDataAccess(null, indexStore, null, null, "SH000905");
            assertEquals("SH000905", access.snapshotBenchmarkCode());
            assertEquals(100.0, access.benchmarkClose("SH000905", monday.minusDays(1))
                .orElseThrow(), 1e-9);

            // 追加未来行不应改变过去的前收
            indexStore.upsert("SH000905", List.of(new IndexKLineStore.Bar(
                monday.plusDays(1), bd(120), bd(120), bd(120), bd(120), 1000)));
            assertEquals(100.0, access.benchmarkClose("SH000905", monday.minusDays(1))
                .orElseThrow(), 1e-9);

            // 删除周五后，周日向前回溯没有更早报价 → 缺基准
            db.execute("DELETE FROM kline_index WHERE code='SH000905' AND trade_date=?",
                friday.toString());
            access.resetRunCaches();
            assertTrue(access.benchmarkClose("SH000905", monday.minusDays(1)).isEmpty());
        } finally {
            db.close();
        }
    }

    @Test
    void twoHundredFiftyDaysUseOneWindowQueryPerDay() {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("measure.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var indexStore = new IndexKLineStore(db);
            var bars = new ArrayList<KLineBar>();
            var start = LocalDate.of(2024, 1, 1);
            for (int i = 0; i < 300; i++) {
                var d = start.plusDays(i);
                bars.add(new IndexKLineStore.Bar(d, bd(100 + i), bd(101 + i),
                    bd(99 + i), bd(100 + i), 1000));
            }
            indexStore.upsert("SH000905", bars);
            var access = new KLineMarketDataAccess(null, indexStore, null, null, "SH000905");
            assertEquals("SH000905", access.snapshotBenchmarkCode());
            long heapBefore = usedHeapAfterGc();
            for (int i = 0; i < 250; i++) {
                assertTrue(access.benchmarkClose("SH000905", start.plusDays(i)).isPresent());
            }
            long heapAfter = usedHeapAfterGc();
            assertEquals(250, access.benchmarkWindowQueries(),
                "250 个交易日应各取一次窗口，不得按同一日重复宽查询");
            assertTrue(access.benchmarkWindowRows() >= 250 * 100,
                "返回行数应可审计且覆盖每日窗口");
            assertTrue(heapAfter - heapBefore < 128L * 1024 * 1024,
                "250 日窗口缓存不应保留超过 128MB 堆");
            assertEquals(250, ((Number) access.metrics().get("benchmarkWindowQueries")).intValue());
            assertTrue(((Number) access.metrics().get("benchmarkWindowRows")).intValue() > 0);
        } finally {
            db.close();
        }
    }

    private static BigDecimal bd(double v) { return BigDecimal.valueOf(v); }

    private static long usedHeapAfterGc() {
        System.gc();
        try { Thread.sleep(50); } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        var rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }
}
