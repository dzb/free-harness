package com.jujin.harness.market.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class IndustryHistoryStoreTest {

    @Test
    void asOfQueryAndJsonlImport(@TempDir Path dir) throws Exception {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("h.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var store = new IndustryHistoryStore(db);
            store.record("600519", "白酒", LocalDate.of(2024, 1, 2));
            store.record("600519", "食品饮料", LocalDate.of(2025, 6, 3));
            store.record("000001", "银行", LocalDate.of(2024, 2, 1));

            assertEquals("白酒", store.industryAt("600519", LocalDate.of(2024, 12, 31)));
            assertEquals("食品饮料", store.industryAt("600519", LocalDate.of(2025, 6, 3)));
            assertNull(store.industryAt("600519", LocalDate.of(2023, 12, 31)));
            assertEquals(2, store.snapshotAt(LocalDate.of(2024, 12, 31)).size());

            Path jsonl = dir.resolve("stock_info_history.jsonl");
            Files.writeString(jsonl, """
                {"code":"600519","industry":"食品饮料","effectiveFrom":"2026-01-05T09:30:00Z"}
                {"code":"000001","industry":"银行","effectiveFrom":"2026-01-05T09:30:00Z"}
                """);
            assertEquals(2, store.importJsonl(jsonl));
            assertEquals("食品饮料", store.industryAt("600519", LocalDate.of(2026, 1, 6)));
            assertTrue(store.coverage().containsKey("replayFrom"));
        } finally {
            db.close();
        }
    }
}
