package com.jujin.harness.market.service;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.IndustryHistoryStore;
import com.jujin.harness.market.store.StockEnrichmentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** stock_info.jsonl → stock_enrichment + 分类历史收敛。 */
class StockInfoEnricherTest {

    @Test
    void warmupImportsLegacyJsonlOnceThenLoadsFromDb(@TempDir Path dir) throws Exception {
        String[] keys = {"harness.app.dir", "harness.data.dir", "harness.runtime.dir",
            "harness.config.dir", "harness.log.dir"};
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            System.setProperty("harness.app.dir", dir.resolve("app").toString());
            System.setProperty("harness.data.dir", dir.resolve("data").toString());
            System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
            System.setProperty("harness.config.dir", dir.resolve("config").toString());
            System.setProperty("harness.log.dir", dir.resolve("logs").toString());
            var cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
            Files.createDirectories(cacheDir);
            String now = Instant.now().toString();
            Path info = cacheDir.resolve("stock_info.jsonl");
            Path hist = cacheDir.resolve("stock_info_history.jsonl");
            Files.writeString(hist,
                "{\"code\":\"600519\",\"industry\":\"白酒\","
                    + "\"conceptTags\":[\"白酒\",\"消费\"],"
                    + "\"effectiveFrom\":\"2024-01-02T00:00:00Z\"}\n");
            Files.writeString(info,
                "{\"code\":\"600519\",\"industry\":\"白酒\","
                    + "\"conceptTags\":[\"白酒\",\"消费\"],\"enrichedAt\":\"" + now + "\"}\n"
                    + "{\"code\":\"000001\",\"industry\":\"银行\","
                    + "\"conceptTags\":[\"银行\"],\"enrichedAt\":\"" + now + "\"}\n");

            var db = Database.create(PoolConfig.defaults(
                "jdbc:sqlite:" + dir.resolve("market.db") + "?busy_timeout=10000", "sa", ""));
            try {
                var history = new IndustryHistoryStore(db);
                var enrichment = new StockEnrichmentStore(db);
                var enricher = new StockInfoEnricher(null, history, enrichment);
                enricher.warmup();

                assertEquals(2, enrichment.count(Market.CN));
                var e = enrichment.get("600519", Market.CN).orElseThrow();
                assertEquals("白酒", e.industry());
                assertEquals(List.of("白酒", "消费"), e.conceptTags());
                assertEquals(List.of("白酒", "消费"), enricher.peekCache("600519").conceptTags());
                var versions = history.conceptHistory(Market.CN).get("600519");
                assertNotNull(versions, "导入应写入含 concept_tags 的分类历史");
                assertTrue(versions.stream().anyMatch(v ->
                    v.conceptTags().equals(List.of("白酒", "消费"))));

                // 删除旧 JSONL 后，新实例仍从 stock_enrichment 加载
                Files.delete(info);
                Files.delete(hist);
                var enricher2 = new StockInfoEnricher(null, history, enrichment);
                enricher2.warmup();
                assertEquals(List.of("银行"), enricher2.peekCache("000001").conceptTags());
                assertEquals("银行", enricher2.peekCache("000001").industry());
            } finally {
                db.close();
            }
        } finally {
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }
}
