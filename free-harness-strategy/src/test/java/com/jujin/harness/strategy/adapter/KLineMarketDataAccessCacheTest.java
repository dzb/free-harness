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
            var d = start.plusDays(40);
            assertTrue(access.benchmarkClose("SH000905", d).isPresent());
            assertTrue(access.benchmarkClose("SH000905", d.minusDays(1)).isPresent());
            assertEquals(1, access.benchmarkWindowQueries(),
                "同一交易日及前一日应复用同一窗口");

            assertTrue(access.benchmarkClose("SH000905", d.plusDays(1)).isPresent());
            assertEquals(2, access.benchmarkWindowQueries(), "新交易日才重新取窗口");
        } finally {
            db.close();
        }
    }

    private static BigDecimal bd(double v) { return BigDecimal.valueOf(v); }
}
