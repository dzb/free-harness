package com.jujin.harness.market.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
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

    @Test
    void conceptTagsRoundTripAndLegacyColumnMigration(@TempDir Path dir) throws Exception {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("h2.db") + "?busy_timeout=10000", "sa", ""));
        try {
            // 旧表结构（无 concept_tags 列）→ Store 构造时应自动补列
            db.execute("""
                CREATE TABLE stock_industry_history (
                    market CHAR(2) NOT NULL, code CHAR(6) NOT NULL,
                    industry VARCHAR(64) NOT NULL, effective_date DATE NOT NULL,
                    source VARCHAR(32) NOT NULL DEFAULT 'stock_info',
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (market, code, effective_date))
                """);
            var store = new IndustryHistoryStore(db);
            store.record("600519", "白酒", List.of("白酒", "消费"), LocalDate.of(2024, 1, 2));
            store.record("600519", "食品饮料", List.of("食品饮料", "消费"),
                LocalDate.of(2025, 6, 3));
            // 仅标签变化（行业空）不覆盖旧行业
            store.record("600519", "", List.of("新概念"), LocalDate.of(2025, 7, 1));

            var hist = store.conceptHistory(com.jujin.harness.market.Market.CN).get("600519");
            assertEquals(3, hist.size());
            assertEquals(List.of("白酒", "消费"), hist.get(0).conceptTags());
            assertEquals(List.of("新概念"), hist.get(2).conceptTags());
            assertEquals("食品饮料", store.industryAt("600519", LocalDate.of(2025, 7, 2)),
                "仅标签更新不得清空既有行业");
            assertEquals("食品饮料",
                store.snapshotAt(LocalDate.of(2025, 7, 2)).get("600519"));

            // JSONL 导入同时解析 conceptTags
            Path jsonl = dir.resolve("legacy.jsonl");
            Files.writeString(jsonl, "{\"code\":\"000001\",\"effectiveFrom\":"
                + "\"2025-08-01T00:00:00Z\",\"conceptTags\":[\"概念A\"]}\n");
            assertEquals(1, store.importJsonl(jsonl));
            var v = store.conceptHistory(com.jujin.harness.market.Market.CN).get("000001");
            assertEquals(1, v.size());
            assertEquals(List.of("概念A"), v.get(0).conceptTags());
        } finally {
            db.close();
        }
    }
}
