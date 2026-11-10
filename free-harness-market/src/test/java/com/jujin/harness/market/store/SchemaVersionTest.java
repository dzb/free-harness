package com.jujin.harness.market.store;
import com.jujin.harness.market.cache.ConsensusCache;
import com.jujin.harness.market.cache.DateCacheBase;
import com.jujin.harness.market.cache.FundFlowCache;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * JSONL 缓存 schema 版本标识测试 — 数据行格式变更可检测，旧格式文件兼容或作废。
 *
 * <p>注意：append 为异步写（单线程 executor），直接读文件前必须先调用一次
 * query/earliestDate 等串行读方法作为屏障（读任务排在写任务之后）。
 */
class SchemaVersionTest {

    private static final LocalDate D = LocalDate.of(2026, 8, 10);

    @Test
    void headerWrittenOnFirstAppend(@TempDir Path dir) throws Exception {
        var cache = new FundFlowCache(dir);
        try {
            cache.append("600519", "主力流入", D);
            cache.query("600519", D); // 屏障：等待写完成

            var f = findShardedFile(dir, "fundflow", "600519");
            var lines = Files.readAllLines(f);
            assertEquals("{\"__schema\":\"fundflow.v1\"}", lines.get(0), "首行应为 schema header");
            assertEquals(2, lines.size(), "header + 1 数据行");

            var q = cache.query("600519", D);
            assertEquals(1, q.size(), "查询不应包含 header");
            assertTrue(q.get(0).contains("主力流入"));
        } finally {
            cache.close();
        }
    }

    @Test
    void rollingPreservesHeader(@TempDir Path dir) throws Exception {
        var cache = new FundFlowCache(dir);
        try {
            for (int i = 0; i < 250; i++) {
                cache.append("600519", "flow-" + i, LocalDate.of(2026, 1, 1).plusDays(i));
            }
            cache.query("600519", LocalDate.of(2027, 1, 1)); // 屏障

            var f = findShardedFile(dir, "fundflow", "600519");
            var lines = Files.readAllLines(f);
            assertEquals("{\"__schema\":\"fundflow.v1\"}", lines.get(0), "滚动淘汰后 header 仍为首行");
            assertEquals(201, lines.size(), "header + 200 数据行");
            assertEquals(200, cache.query("600519", LocalDate.of(2027, 1, 1)).size());
        } finally {
            cache.close();
        }
    }

    @Test
    void mismatchedHeaderTreatsCacheStale(@TempDir Path dir) throws Exception {
        var cache = new FundFlowCache(dir);
        try {
            Path f = shardedFile(dir, "600519");
            Files.createDirectories(f.getParent());
            Files.writeString(f,
                "{\"__schema\":\"fundflow.v2\"}\n{\"date\":\"2026-08-01\",\"content\":\"旧版本数据\"}\n",
                StandardCharsets.UTF_8);

            assertTrue(cache.query("600519", D).isEmpty(), "版本不匹配应视为无数据（触发重抓）");
            assertTrue(cache.earliestDate("600519").isEmpty(), "日期扫描同样应忽略过期缓存");

            // 再次写入 → 整体重建为当前版本
            cache.append("600519", "新数据", D);
            cache.query("600519", D); // 屏障

            var q = cache.query("600519", D);
            assertEquals(1, q.size(), "重建后只应看到新数据");
            assertTrue(q.get(0).contains("新数据"));
            var lines = Files.readAllLines(f);
            assertEquals("{\"__schema\":\"fundflow.v1\"}", lines.get(0), "重建后 header 应为当前版本");
        } finally {
            cache.close();
        }
    }

    @Test
    void legacyHeaderlessFileReadableAtV1(@TempDir Path dir) throws Exception {
        var cache = new FundFlowCache(dir);
        try {
            Path f = shardedFile(dir, "600519");
            Files.createDirectories(f.getParent());
            // 存量旧格式：无 header（= v1）
            Files.writeString(f, "{\"date\":\"2026-06-01\",\"content\":\"历史数据\"}\n",
                StandardCharsets.UTF_8);

            var q = cache.query("600519", LocalDate.of(2026, 6, 2));
            assertEquals(1, q.size(), "v1 存量文件应兼容读取");
            assertTrue(q.get(0).contains("历史数据"));

            // 再写入 → 补 header，历史保留
            cache.append("600519", "新数据", D);
            cache.query("600519", D); // 屏障

            var all = cache.query("600519", D);
            assertEquals(2, all.size(), "补 header 不应丢历史数据");
            var lines = Files.readAllLines(f);
            assertEquals("{\"__schema\":\"fundflow.v1\"}", lines.get(0));
        } finally {
            cache.close();
        }
    }

    @Test
    void dedupIgnoresHeader(@TempDir Path dir) throws Exception {
        var cache = new ConsensusCache(dir);
        try {
            var recs = List.of(
                new ConsensusCache.ConsensusRecord("2026", 12, 2.5, 20.0, 1.2));
            cache.append("600519", D, recs);
            cache.append("600519", D, recs);
            cache.query("600519", D); // 屏障

            Path f = dir.resolve("market/consensus/600519.jsonl");
            var lines = Files.readAllLines(f);
            assertEquals("{\"__schema\":\"consensus.v1\"}", lines.get(0), "dedup 路径也应写 header");
            assertEquals(2, lines.size(), "header + 1 数据行");
            assertEquals(1, cache.query("600519", D).size(), "重复回填仍不应产生重复行");
        } finally {
            cache.close();
        }
    }

    /** 复刻 DateCacheBase 桶算法，定位分片文件。 */
    private static Path shardedFile(Path dir, String code) {
        String bucket = String.format("%02x", (code.hashCode() & 0x7fffffff) % 256);
        return dir.resolve("market/fundflow").resolve(bucket).resolve(code + ".jsonl");
    }

    private static Path findShardedFile(Path dir, String sub, String code) throws Exception {
        try (var walk = Files.walk(dir.resolve("market/" + sub))) {
            return walk.filter(p -> p.getFileName().toString().equals(code + ".jsonl"))
                .findFirst().orElseThrow();
        }
    }
}