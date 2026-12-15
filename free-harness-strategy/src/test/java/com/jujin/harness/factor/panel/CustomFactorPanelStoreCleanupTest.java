package com.jujin.harness.factor.panel;

import com.jujin.harness.kernel.DbActivityGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** E5c-2 自定义面板治理：stats() 与 cleanup(maxBytes) 契约。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CustomFactorPanelStoreCleanupTest {

    @TempDir
    Path dir;

    private static CustomFactorPanelStore.PanelKey key(String paramsHash) {
        return new CustomFactorPanelStore.PanelKey("custom:fa@1", 1, "src", 1, 1,
            paramsHash, "CN", "r1");
    }

    private CustomFactorPanelStore store(String sub) {
        return new CustomFactorPanelStore(dir.resolve(sub), null, () -> "r1");
    }

    private static long num(Map<String, Object> m, String key) {
        Object v = m.get(key);
        assertNotNull(v, "缺少字段 " + key + " in " + m);
        return ((Number) v).longValue();
    }

    private static long fileSize(Path p) throws Exception {
        return Files.size(p);
    }

    @Test
    void statsEmptyAndMultiKeyMultiDate() throws Exception {
        var s = store("empty");
        var empty = s.stats();
        assertEquals(s.root().toString(), empty.get("root"));
        assertEquals(0L, num(empty, "files"));
        assertEquals(0L, num(empty, "keys"));
        assertEquals(0L, num(empty, "bytes"));
        assertNull(empty.get("firstDate"));
        assertNull(empty.get("lastDate"));

        var k1 = key("ph1");
        var k2 = key("ph2");
        Map<String, Double> payload = Map.of("c", 1.5);
        String[] dates = {"2026-12-01", "2026-12-02", "2026-12-03"};
        for (String d : dates) {
            s.write(k1, d, payload);
            s.write(k2, d, payload);
        }
        // 非法/无关文件不计入 stats。
        Path k1Dir = s.keyDir(k1);
        Files.writeString(k1Dir.resolve("not-a-date.json"), "x", StandardCharsets.UTF_8);
        Files.writeString(k1Dir.resolve("notes.txt"), "x", StandardCharsets.UTF_8);
        Files.writeString(k1Dir.resolve("junk.tmp"), "x", StandardCharsets.UTF_8);

        long one = Files.size(k1Dir.resolve("2026-12-01.json"));
        var st = s.stats();
        assertEquals(6L, num(st, "files"), "只统计合法日期 .json");
        assertEquals(2L, num(st, "keys"));
        assertEquals(one * 6, num(st, "bytes"));
        assertEquals("2026-12-01", st.get("firstDate"));
        assertEquals("2026-12-03", st.get("lastDate"));
    }

    @Test
    void cleanupPrunesOldestDatesToBudgetAndRemovesEmptyDirs() throws Exception {
        var s = store("prune");
        var k1 = key("ph1");
        var k2 = key("ph2");
        Map<String, Double> payload = Map.of("c", 1.5);
        String[] dates = {"2026-12-01", "2026-12-02", "2026-12-03"};
        for (String d : dates) {
            s.write(k1, d, payload);
            s.write(k2, d, payload);
        }
        long one = fileSize(s.keyDir(k1).resolve("2026-12-01.json"));

        // maxBytes=2*one：6 个文件同日成对删掉最旧 D1、D2，保留 D3 两个 key 文件。
        var r1 = s.cleanup(one * 2);
        assertEquals(one * 2, num(r1, "maxBytes"));
        assertEquals(one * 2, num(r1, "keptBytes"));
        assertEquals(one * 4, num(r1, "freedBytes"));
        assertEquals(4L, num(r1, "removedFiles"));
        assertEquals(0L, num(r1, "removedDirs"));
        assertEquals(2L, num(r1, "prunedDates"), "D1/D2 有文件被删");
        assertEquals(0L, num(r1, "staleTempsRemoved"));
        assertFalse(s.has(k1, "2026-12-01"));
        assertFalse(s.has(k2, "2026-12-01"));
        assertFalse(s.has(k1, "2026-12-02"));
        assertFalse(s.has(k2, "2026-12-02"));
        assertTrue(s.has(k1, "2026-12-03"));
        assertTrue(s.has(k2, "2026-12-03"));
        assertEquals(one * 2, num(s.stats(), "bytes"), "剩余仅 D3 两个 key 文件");

        // 再裁到 one：删除 D3 两个文件，两个 key 目录都变空并被清理。
        var r2 = s.cleanup(one);
        assertEquals(one, num(r2, "maxBytes"));
        assertEquals(0L, num(r2, "keptBytes"));
        assertEquals(one * 2, num(r2, "freedBytes"));
        assertEquals(2L, num(r2, "removedFiles"));
        assertEquals(2L, num(r2, "removedDirs"));
        assertEquals(1L, num(r2, "prunedDates"));
        assertEquals(0L, num(s.stats(), "files"));
        assertEquals(0L, num(s.stats(), "keys"));
        assertFalse(Files.exists(s.keyDir(k1)));
        assertFalse(Files.exists(s.keyDir(k2)));

        // 空目录/不存在目录安全返回 0。
        var emptyClean = s.cleanup(one);
        assertEquals(one, num(emptyClean, "maxBytes"));
        assertEquals(0L, num(emptyClean, "freedBytes"));
        assertEquals(0L, num(emptyClean, "removedFiles"));
        assertEquals(0L, num(emptyClean, "keptBytes"));
        assertEquals(0L, num(emptyClean, "staleTempsRemoved"));
    }

    @Test
    void nonPositiveBudgetKeepsFilesButCleansOnlyStaleTmp() throws Exception {
        var s = store("tmp");
        var k = key("ph1");
        s.write(k, "2026-12-01", Map.of("c", 1.5));
        Path keyDir = s.keyDir(k);
        long before = num(s.stats(), "files");

        Path oldTmp = keyDir.resolve("old.tmp");
        Path newTmp = keyDir.resolve("new.tmp");
        Path unrelated = keyDir.resolve("notes.txt");
        Files.writeString(oldTmp, "old", StandardCharsets.UTF_8);
        Files.writeString(newTmp, "new", StandardCharsets.UTF_8);
        Files.writeString(unrelated, "keep", StandardCharsets.UTF_8);
        long oldTime = System.currentTimeMillis() - 2L * 60 * 60 * 1000;
        Files.setLastModifiedTime(oldTmp, FileTime.fromMillis(oldTime));

        var r = s.cleanup(0);
        assertEquals(0L, num(r, "maxBytes"));
        assertEquals(0L, num(r, "removedFiles"));
        assertEquals(before, num(s.stats(), "files"), "maxBytes=0 不按容量裁剪");
        assertTrue(s.has(k, "2026-12-01"));
        assertEquals(1L, num(r, "staleTempsRemoved"), "只删超过 1 小时陈旧 tmp");
        assertFalse(Files.exists(oldTmp));
        assertTrue(Files.exists(newTmp), "新 tmp 必须保留");
        assertTrue(Files.exists(unrelated), "无关文件不得删除");
        assertTrue(num(r, "keptBytes") > 0);

        var neg = s.cleanup(-5);
        assertEquals(-5L, num(neg, "maxBytes"));
        assertEquals(0L, num(neg, "removedFiles"));
        assertTrue(s.has(k, "2026-12-01"), "负数 maxBytes 同样不裁剪");
    }

    @Test
    void cleanupSkipsWhenGuardRunningOrCollecting() throws Exception {
        var s = store("guard");
        var k = key("ph1");
        s.write(k, "2026-12-01", Map.of("c", 1.5));
        long one = fileSize(s.keyDir(k).resolve("2026-12-01.json"));

        assertTrue(DbActivityGuard.begin(), "应能领取运行态互斥");
        try {
            var skipped = s.cleanup(0);
            Object reason = skipped.get("skipped");
            assertNotNull(reason, "运行中应返回 skipped: " + skipped);
            assertFalse(String.valueOf(reason).isBlank());
            assertEquals(0L, num(skipped, "maxBytes"));
            assertTrue(s.has(k, "2026-12-01"), "跳过时不得删除文件");
            assertTrue(DbActivityGuard.isRunning(), "cleanup 不得 end 测试持有的 guard");
        } finally {
            DbActivityGuard.end();
        }
        assertFalse(DbActivityGuard.isRunning(), "测试自己 end 后 guard 应释放");

        assertTrue(DbActivityGuard.beginCollection(), "应能领取采集态互斥");
        try {
            var skipped = s.cleanup(one);
            Object reason = skipped.get("skipped");
            assertNotNull(reason, "采集中应返回 skipped: " + skipped);
            assertFalse(String.valueOf(reason).isBlank());
            assertEquals(one, num(skipped, "maxBytes"));
            assertTrue(s.has(k, "2026-12-01"), "跳过时不得删除文件");
            assertTrue(DbActivityGuard.isCollecting(), "cleanup 不得 end 测试持有的采集态");
        } finally {
            DbActivityGuard.endCollection();
        }
        assertFalse(DbActivityGuard.isCollecting());
    }

    @Test
    void sharedLeaseSkipsCleanupAndNormalCleanupReleasesGuard() throws Exception {
        var s = store("lease");
        var k = key("ph");
        s.write(k, "2026-12-01", Map.of("c", 1.5));
        s.write(k, "2026-12-02", Map.of("c", 1.5));
        long one = fileSize(s.keyDir(k).resolve("2026-12-01.json"));

        var lease = CustomFactorPanelStore.acquireSharedLease();
        try {
            assertNotNull(lease);
            var skipped = s.cleanup(0);
            Object reason = skipped.get("skipped");
            assertNotNull(reason, "持共享租约期间 cleanup 应返回 skipped: " + skipped);
            assertEquals("自定义面板正在使用中，跳过清理", String.valueOf(reason));
            assertEquals(0L, num(skipped, "maxBytes"));
            assertTrue(s.has(k, "2026-12-01"));
            assertTrue(s.has(k, "2026-12-02"), "跳过时不得删除任何文件");

            // 租约不占 ACCESS 锁：另一线程的 write/delete 不被阻塞。
            var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                var f = pool.submit(() -> {
                    s.write(k, "2026-12-03", Map.of("c", 2.5));
                    boolean deleted = s.delete(k, "2026-12-03");
                    return deleted;
                });
                assertTrue(f.get(2, java.util.concurrent.TimeUnit.SECONDS),
                    "长时租约期间写/删不得被锁阻塞");
            } finally {
                pool.shutdownNow();
            }
            assertFalse(s.has(k, "2026-12-03"));
        } finally {
            lease.close();
            lease.close();   // 幂等 close 不得重复扣减租约计数
        }

        // 释放租约后 cleanup 正常裁剪，且结束后不残留 DbActivityGuard running。
        var trimmed = s.cleanup(one);
        assertNull(trimmed.get("skipped"), "释放租约后应正常清理: " + trimmed);
        assertEquals(1L, num(trimmed, "removedFiles"));
        assertEquals(one, num(trimmed, "keptBytes"));
        assertFalse(s.has(k, "2026-12-01"));
        assertTrue(s.has(k, "2026-12-02"));
        assertFalse(DbActivityGuard.isRunning(), "cleanup 后 guard 不得残留 running");
        assertTrue(DbActivityGuard.begin(), "cleanup 后应可重新领取运行态互斥");
        DbActivityGuard.end();
    }

    @Test
    void preexistingEmptyKeyAndUnrelatedDirsCleanup() throws Exception {
        var root = dir.resolve("emptydirs");
        Files.createDirectories(root);
        Path emptyKey1 = Files.createDirectories(root.resolve("a".repeat(64)));
        Path emptyKey2 = Files.createDirectories(root.resolve("b".repeat(64)));
        Path nonHexEmpty = Files.createDirectories(root.resolve("not-a-key-hex-empty"));
        Path unrelated = Files.createDirectories(root.resolve("unrelated-dir"));
        Path keepFile = unrelated.resolve("notes.txt");
        Files.writeString(keepFile, "keep", StandardCharsets.UTF_8);

        var s = new CustomFactorPanelStore(root, null, () -> "r1");
        var r = s.cleanup(0);
        assertEquals(2L, num(r, "removedDirs"), "仅 64 位 hex 空 key 目录应被清理: " + r);
        assertEquals(0L, num(r, "removedFiles"));
        assertFalse(Files.exists(emptyKey1));
        assertFalse(Files.exists(emptyKey2));
        assertTrue(Files.isDirectory(nonHexEmpty), "非 hex 无关空目录必须保留且不计数");
        assertEquals(0L, num(r, "removedDirs") - 2L);
        assertTrue(Files.isDirectory(unrelated));
        assertTrue(Files.exists(keepFile), "无关文件目录不得删除");
        assertTrue(Files.isDirectory(root), "root 自身保留");
        assertEquals(0L, num(s.stats(), "keys"));
    }

    @Test
    void symlinkKeyDirAndDateFileAreNotFollowedOrDeleted() throws Exception {
        var root = dir.resolve("symlink-root");
        Files.createDirectories(root);
        Path outside = Files.createDirectories(dir.resolve("outside-panels"));
        Path outsideFile = outside.resolve("2026-12-01.json");
        Files.writeString(outsideFile, "{\"c\":1.0}\n", StandardCharsets.UTF_8);
        Path linkKey = root.resolve("link-key-dir");
        Files.createSymbolicLink(linkKey, outside);

        var s = new CustomFactorPanelStore(root, null, () -> "r1");
        var stats = s.stats();
        assertEquals(0L, num(stats, "files"), "symlink key 目录不得计入 files");
        assertEquals(0L, num(stats, "keys"));
        var r1 = s.cleanup(0);
        assertEquals(0L, num(r1, "removedFiles"));
        assertEquals(0L, num(r1, "removedDirs"));
        assertTrue(Files.exists(outsideFile), "不得删除外部目标文件");
        assertTrue(Files.isSymbolicLink(linkKey), "symlink 目录本身不应被当 key 目录删除");

        // 真实 key 目录内的 symlink 日期文件也不计入、不删除。
        Path realKey = Files.createDirectories(root.resolve("real-key"));
        Path outsideFile2 = outside.resolve("2026-12-02.json");
        Files.writeString(outsideFile2, "{\"c\":2.0}\n", StandardCharsets.UTF_8);
        Path linkFile = realKey.resolve("2026-12-02.json");
        Files.createSymbolicLink(linkFile, outsideFile2);
        var stats2 = s.stats();
        assertEquals(0L, num(stats2, "files"), "symlink 日期文件不得计入 stats");
        var r2 = s.cleanup(0);
        assertEquals(0L, num(r2, "removedFiles"));
        assertTrue(Files.exists(outsideFile2), "不得删除 symlink 指向的外部文件");
    }

    @Test
    void rootSymlinkIsNotFollowedByCrudStatsOrCleanup() throws Exception {
        Path target = Files.createDirectories(dir.resolve("external-root"));
        Path linkRoot = dir.resolve("symlink-root-panels");
        Files.createSymbolicLink(linkRoot, target);
        var s = new CustomFactorPanelStore(linkRoot, null, () -> "r1");
        var k = key("ph");

        // 目标目录中按真实 keyDir 布局预置面板文件。
        Path targetKey = Files.createDirectories(target.resolve(
            s.keyDir(k).getFileName().toString()));
        Path targetFile = targetKey.resolve("2026-12-01.json");
        String original = "{\"c\":1.0}\n";
        Files.writeString(targetFile, original, StandardCharsets.UTF_8);

        assertTrue(s.read(k, "2026-12-01").isEmpty(), "root symlink 时 read 必须返回空");
        assertFalse(s.has(k, "2026-12-01"), "root symlink 时 has 必须 false");
        assertFalse(s.delete(k, "2026-12-01"), "root symlink 时 delete 必须 false");
        var ex = assertThrows(IllegalArgumentException.class,
            () -> s.write(k, "2026-12-01", Map.of("c", 2.0)),
            "root symlink 时 write 必须拒绝");
        assertTrue(ex.getMessage().contains("symlink") || ex.getMessage().contains("根目录"),
            ex.getMessage());
        assertEquals(original, Files.readString(targetFile, StandardCharsets.UTF_8),
            "外部目标文件不得被修改");
        assertFalse(Files.exists(target.resolve(
            s.keyDir(k).getFileName().toString()).resolve("2026-12-02.json")));

        var stats = s.stats();
        assertEquals(0L, num(stats, "files"), "root 为 symlink 时不得跟随统计");
        assertEquals(0L, num(stats, "keys"));
        var r = s.cleanup(0);
        assertEquals(0L, num(r, "removedFiles"));
        assertEquals(0L, num(r, "removedDirs"));
        assertEquals(0L, num(r, "freedBytes"));
        assertTrue(Files.exists(targetFile), "不得删除外部目标文件");
        assertTrue(Files.isSymbolicLink(linkRoot));
    }

    @Test
    void nonHexDirectoryWithPanelAndOldTmpIsIgnoredEntirely() throws Exception {
        Path root = Files.createDirectories(dir.resolve("nonhex"));
        Path unrelated = Files.createDirectories(root.resolve("unrelated-dir"));
        Path dateFile = unrelated.resolve("2026-12-01.json");
        Files.writeString(dateFile, "{\"c\":1.0}\n", StandardCharsets.UTF_8);
        Path oldTmp = unrelated.resolve("old.tmp");
        Files.writeString(oldTmp, "old", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(oldTmp,
            FileTime.fromMillis(System.currentTimeMillis() - 2L * 60 * 60 * 1000));

        var s = new CustomFactorPanelStore(root, null, () -> "r1");
        var st = s.stats();
        assertEquals(0L, num(st, "files"), "非 hex 目录不得计入 stats");
        assertEquals(0L, num(st, "keys"));
        assertEquals(0L, num(st, "bytes"));
        assertNull(st.get("firstDate"));
        assertNull(st.get("lastDate"));

        var r0 = s.cleanup(0);
        assertEquals(0L, num(r0, "removedFiles"));
        assertEquals(0L, num(r0, "freedBytes"));
        assertEquals(0L, num(r0, "removedDirs"));
        assertEquals(0L, num(r0, "staleTempsRemoved"));
        assertTrue(Files.exists(oldTmp), "非 hex 目录内陈旧 tmp 不得被清理");

        var r1 = s.cleanup(1);
        assertEquals(0L, num(r1, "removedFiles"));
        assertEquals(0L, num(r1, "freedBytes"));
        assertEquals(0L, num(r1, "removedDirs"));
        assertTrue(Files.exists(dateFile), "非 hex 目录内日期 json 不得被清理");
        assertTrue(Files.isDirectory(unrelated));
    }
}
