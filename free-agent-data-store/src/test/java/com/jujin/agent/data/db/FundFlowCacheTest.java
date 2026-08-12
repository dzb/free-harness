package com.jujin.agent.data.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FundFlowCache 测试 — 写入/查询、ts 时戳、滚动上限。
 */
class FundFlowCacheTest {

    @Test
    void appendQueryAndTs(@TempDir Path dir) {
        var cache = new FundFlowCache(dir);
        try {
            cache.append("600519", "主力净流入 1.2亿", LocalDate.of(2026, 8, 5));
            cache.append("600519", "主力净流出 0.3亿", LocalDate.of(2026, 8, 6));

            var all = cache.query("600519", LocalDate.of(2026, 8, 7));
            assertEquals(2, all.size());

            var before = cache.query("600519", LocalDate.of(2026, 8, 5));
            assertEquals(1, before.size());

            assertTrue(cache.latestTs("600519").isPresent(), "应有抓取时戳");
            assertTrue(cache.latestTs("600519").get().isBefore(Instant.now().plusSeconds(5)));
            assertEquals(LocalDate.of(2026, 8, 5), cache.earliestDate("600519").orElse(null),
                "earliestDate 应为最早写入的那行");
        } finally {
            cache.close();
        }
    }

    @Test
    void rollingCap(@TempDir Path dir) {
        var cache = new FundFlowCache(dir);
        try {
            for (int i = 0; i < 250; i++) {
                cache.append("600519", "flow-" + i, LocalDate.of(2026, 1, 1).plusDays(i));
            }
            var lines = cache.query("600519", LocalDate.of(2027, 1, 1));
            assertTrue(lines.size() <= 200, "滚动窗口应保留最新 200 行，实际 " + lines.size());
            assertTrue(lines.get(lines.size() - 1).contains("flow-249"));
        } finally {
            cache.close();
        }
    }
}
