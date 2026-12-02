package com.jujin.harness.market.cache;
import com.jujin.harness.market.cache.NewsCache;

import com.jujin.harness.market.client.NewsClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * NewsCache 测试 — ts 时戳往返、滚动上限、分片路径、旧行 mtime 回退。
 * append/query 均经同一单线程 executor 串行化，调用 query 即隐式等待写入完成。
 */
class NewsCacheTest {

    private static NewsClient.NewsArticle article(String title, LocalDate date) {
        return new NewsClient.NewsArticle(title, "摘要-" + title, "eastmoney", date, "http://x/" + title);
    }

    @Test
    void appendQueryRoundTrip(@TempDir Path dir) {
        var cache = new NewsCache(dir);
        try {
            cache.append("600519", List.of(
                article("新闻A", LocalDate.of(2026, 8, 1)),
                article("新闻B", LocalDate.of(2026, 8, 5))), LocalDate.of(2026, 8, 5));

            var all = cache.query("600519", LocalDate.of(2026, 8, 6));
            assertEquals(2, all.size());
            assertTrue(all.get(0).contains("新闻A"));
            assertTrue(all.get(1).contains("新闻B"));

            // as-of 过滤
            var before = cache.query("600519", LocalDate.of(2026, 8, 2));
            assertEquals(1, before.size());
            assertTrue(before.get(0).contains("新闻A"));
        } finally {
            cache.close();
        }
    }

    @Test
    void tsRoundTripAndFallback(@TempDir Path dir) throws IOException {
        var cache = new NewsCache(dir);
        try {
            cache.append("600519", List.of(article("T1", LocalDate.of(2026, 8, 1))), LocalDate.of(2026, 8, 1));
            assertTrue(cache.latestTs("600519").isPresent(), "新格式行应带 ts");
            assertTrue(cache.latestTs("600519").get().isBefore(Instant.now().plusSeconds(5)));

            // 手工写入无 ts 的旧格式行 → 回退文件 mtime
            var legacy = findShardedFile(dir, "600519");
            Files.writeString(legacy,
                "{\"date\":\"2026-07-01\",\"title\":\"旧\",\"text\":\"旧行\"}\n",
                StandardCharsets.UTF_8);
            assertTrue(cache.latestTs("600519").isPresent(), "旧行缺 ts 应回退 mtime");
            assertTrue(cache.latestDate("600519").orElseThrow().isEqual(LocalDate.of(2026, 7, 1)));
        } finally {
            cache.close();
        }
    }

    @Test
    void rollingCapKeepsNewestLines(@TempDir Path dir) {
        var cache = new NewsCache(dir);
        try {
            var arts = new java.util.ArrayList<NewsClient.NewsArticle>();
            for (int i = 0; i < 250; i++) {
                arts.add(article("N" + i, LocalDate.of(2026, 1, 1).plusDays(i)));
            }
            cache.append("600519", arts, LocalDate.of(2026, 1, 1).plusDays(249));

            var lines = cache.query("600519", LocalDate.of(2027, 1, 1));
            assertTrue(lines.size() <= 200, "滚动窗口应保留最新 200 行，实际 " + lines.size());
            // 保留的是最新日期
            assertTrue(lines.get(lines.size() - 1).contains("N249"));
        } finally {
            cache.close();
        }
    }

    @Test
    void shardedFileLayout(@TempDir Path dir) throws IOException {
        var cache = new NewsCache(dir);
        try {
            cache.append("600519", List.of(article("A", LocalDate.of(2026, 8, 1))), LocalDate.of(2026, 8, 1));
            cache.append("000001", List.of(article("B", LocalDate.of(2026, 8, 1))), LocalDate.of(2026, 8, 1));
            // append 是单线程异步队列：先 query 排空（读与写同一 executor），再直接看文件
            // ——否则会像 GH run 44427219804 那样在 CI 上读到尚未落盘的分片
            assertEquals(1, cache.query("600519", LocalDate.of(2026, 8, 2)).size());
            assertEquals(1, cache.query("000001", LocalDate.of(2026, 8, 2)).size());
            var p519 = findShardedFile(dir, "600519");
            var p1 = findShardedFile(dir, "000001");
            assertTrue(p519.toString().replace('\\', '/').contains("market/news/"),
                "应位于 market/news 下: " + p519);
            assertEquals(p519.getParent(), findShardedFile(dir, "600519").getParent(),
                "同一 code 的桶目录稳定");
            // 两个 code 的桶目录（大概率不同；即便相同也不影响断言）
            assertTrue(Files.exists(p519) && Files.exists(p1));
        } finally {
            cache.close();
        }
    }

    /** 递归查找某 code 的分片 jsonl（桶号由 code hash 决定，测试动态定位）。 */
    @Test
    void legacyFlatFileMigratedIntoBucketOnAppend(@TempDir Path dir) throws IOException {
        // 模拟升级前旧布局：market/news/600519.jsonl（回测历史数据）
        Path newsDir = dir.resolve("market/news");
        Files.createDirectories(newsDir);
        Files.writeString(newsDir.resolve("600519.jsonl"),
            "{\"date\":\"2026-06-01\",\"title\":\"历史新闻\",\"text\":\"回测数据\"}\n",
            StandardCharsets.UTF_8);

        var cache = new NewsCache(dir);
        try {
            cache.append("600519", List.of(article("新新闻", LocalDate.of(2026, 8, 10))),
                LocalDate.of(2026, 8, 10));

            // 历史 + 新数据都应可见（点时间重放不丢历史）
            var all = cache.query("600519", LocalDate.of(2026, 8, 11));
            assertEquals(2, all.size(), "旧平面文件应迁移进分片桶且与新增合并");
            assertTrue(all.stream().anyMatch(l -> l.contains("历史新闻")));
            assertTrue(all.stream().anyMatch(l -> l.contains("新新闻")));

            // 旧文件已被搬走，数据落在分片桶
            assertFalse(Files.exists(newsDir.resolve("600519.jsonl")), "旧平面文件应被迁移移除");
            assertTrue(Files.exists(findShardedFile(dir, "600519")), "数据应位于分片桶");
        } finally {
            cache.close();
        }
    }

    @Test
    void readFallsBackToLegacyWithoutAppend(@TempDir Path dir) throws IOException {
        // 纯回测读取场景：升级后未对新 code 写入过，历史平面文件仍应被读到
        Path newsDir = dir.resolve("market/news");
        Files.createDirectories(newsDir);
        Files.writeString(newsDir.resolve("000001.jsonl"),
            "{\"date\":\"2026-06-01\",\"title\":\"旧数据\",\"text\":\"仅历史\"}\n",
            StandardCharsets.UTF_8);

        var cache = new NewsCache(dir);
        try {
            var all = cache.query("000001", LocalDate.of(2026, 8, 11));
            assertEquals(1, all.size());
            assertTrue(all.get(0).contains("旧数据"));
            assertTrue(cache.latestTs("000001").isPresent(), "旧平面文件 mtime 应可作为新鲜度参考");
        } finally {
            cache.close();
        }
    }

    private static Path findShardedFile(Path dir, String code) throws IOException {
        try (var walk = Files.walk(dir.resolve("market/news"))) {
            return walk.filter(p -> p.getFileName().toString().equals(code + ".jsonl"))
                .findFirst().orElseThrow(() -> new AssertionError("未找到 " + code + " 的分片文件"));
        }
    }
}
