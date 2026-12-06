package com.jujin.harness.strategy;

import com.jujin.harness.market.store.FinDataEntity;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.client.FundamentalsClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchFactorPipelineTest {

    private static FinDataEntity disclosure(String publish, String eps) {
        return new FinDataEntity("600519", LocalDate.of(2024, 3, 31),
            LocalDate.parse(publish), null, null, null, new BigDecimal(eps), null,
            null, null, null, null, null, null, null, null, null);
    }

    @Test
    void batchHistoryMatchesSingleQuery(@TempDir java.nio.file.Path dir) {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("fund.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var store = new FundamentalsStore(db);
            store.upsert("600519", List.of(
                new FundamentalsClient.FinIndicator("2024-03-31", "2024-04-20", "季报",
                    100.0, 10.0, 10.0, 12.0, 1.0, 20.0, 10.0, 3.0, 1.0, 6.0, 40.0, 1.5, 2.0, 500.0, 300.0),
                new FundamentalsClient.FinIndicator("2024-06-30", "2024-08-20", "季报",
                    100.0, 10.0, 10.0, 12.0, 2.0, 20.0, 10.0, 3.0, 1.0, 6.0, 40.0, 1.5, 2.0, 500.0, 300.0)));
            var asOf = java.time.LocalDate.of(2024, 9, 1);
            var all = store.loadAllRows().get("600519");
            var batch = BatchFactorPipeline.historyLines(all, asOf, 90);
            var single = store.queryHistory("600519", asOf, 90, 16);
            assertEquals(single, batch, "冷/暖入口应看到同一批季度与版本");
        } finally {
            db.close();
        }
    }

    @Test
    void historyLinesSelectsLastVisibleVersionPerQuarter() {
        // SQL 顺序：report_date 降序，visible_date 降序（新版在前）
        var rows = List.of(disclosure("2024-08-20", "2"), disclosure("2024-04-20", "1"));

        var may = BatchFactorPipeline.historyLines(rows, LocalDate.of(2024, 5, 1), 90);
        assertTrue(may.stream().anyMatch(s -> s.contains("\"eps\":1")),
            "5 月应看到 4 月原披露版本: " + may);
        assertFalse(may.stream().anyMatch(s -> s.contains("\"eps\":2")),
            "5 月不能看到 8 月更正版本: " + may);

        var september = BatchFactorPipeline.historyLines(rows, LocalDate.of(2024, 9, 1), 90);
        assertTrue(september.stream().anyMatch(s -> s.contains("\"eps\":2")),
            "9 月应看到 8 月更正版本: " + september);
    }
}
