package com.jujin.harness.market.cache;
import com.jujin.harness.market.cache.SectorCache;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * SectorCache 测试 — 同日快照去重（upsert 语义）、原子重写不留临时文件。
 */
class SectorCacheTest {

    private static final LocalDate D1 = LocalDate.of(2026, 8, 10);
    private static final LocalDate D2 = LocalDate.of(2026, 8, 11);

    private static SectorCache.SectorEntry entry(String name, double pct) {
        return new SectorCache.SectorEntry(name, pct, 10, "leader-" + name);
    }

    @Test
    void sameDateSnapshotIsReplaced(@TempDir Path dir) {
        var cache = new SectorCache(dir);
        try {
            cache.append("eastmoney", "concept", D1, List.of(entry("AI", 2.5)));
            cache.append("eastmoney", "concept", D1, List.of(entry("AI", 9.9))); // 同日重写
            cache.append("eastmoney", "concept", D2, List.of(entry("AI", 3.0)));

            var days = cache.query("eastmoney", "concept", null, null);
            assertEquals(2, days.size(), "同日快照应被替换，文件只留一行一日期");
            var ai = days.stream()
                .filter(d -> d.date().equals(D1))
                .flatMap(d -> d.sectors().stream())
                .findFirst().orElseThrow();
            assertEquals(9.9, ai.changePct(), 0.0001, "最新写入应覆盖同日旧快照");
        } finally {
            cache.close();
        }
    }

    @Test
    void atomicRewriteLeavesNoTempFile(@TempDir Path dir) throws Exception {
        var cache = new SectorCache(dir);
        try {
            for (int i = 0; i < 20; i++) {
                cache.append("eastmoney", "industry", D1.plusDays(i), List.of(entry("bank", 1.0)));
            }
            var days = cache.query("eastmoney", "industry", null, null);
            assertEquals(20, days.size(), "全部快照可读");
        } finally {
            cache.close(); // 等所有串行写完成
        }

        Path sectors = dir.resolve("market/sectors");
        try (var stream = Files.list(sectors)) {
            assertFalse(stream.anyMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                "原子重写不应遗留临时文件");
        }
    }

    @Test
    void multiSourceIsolation(@TempDir Path dir) {
        var cache = new SectorCache(dir);
        try {
            cache.append("eastmoney", "concept", D1, List.of(entry("AI", 2.5)));
            cache.append("derived", "concept", D1, List.of(entry("AI", 1.0)));
            assertEquals(1, cache.query("eastmoney", "concept", null, null).size());
            assertEquals(1, cache.query("derived", "concept", null, null).size());
        } finally {
            cache.close();
        }
    }
}
