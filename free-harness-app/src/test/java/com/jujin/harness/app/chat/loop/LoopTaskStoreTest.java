package com.jujin.harness.app.chat.loop;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Loop 存储：按会话落盘/重载、上限、更新删除、运行状态。 */
class LoopTaskStoreTest {

    private static LoopTask task(String sessionId, String id, long createdAt) {
        return new LoopTask(id, sessionId, "提示-" + id, 60_000, createdAt + 60_000,
            true, createdAt, createdAt, 0, LoopTask.NEVER, "");
    }

    @Test
    void createUpdateDeletePersistAcrossReload(@TempDir Path dir) throws Exception {
        var store = new LoopTaskStore(dir);
        assertTrue(store.create(task("s1", "a", 100)).ok());
        assertTrue(Files.exists(dir.resolve("s1.json")), "按会话分文件落盘");

        var reloaded = new LoopTaskStore(dir);
        List<LoopTask> tasks = reloaded.list("s1");
        assertEquals(1, tasks.size());
        assertEquals("a", tasks.get(0).id());

        var updated = tasks.get(0).withPrompt("新提示", 200);
        assertTrue(reloaded.update(updated).ok());
        var again = new LoopTaskStore(dir);
        assertEquals("新提示", again.get("s1", "a").prompt());
        assertEquals(200, again.get("s1", "a").updatedAt());

        var deleted = again.delete("s1", "a");
        assertTrue(deleted.ok());
        assertNotNull(deleted.task());
        assertNull(new LoopTaskStore(dir).get("s1", "a"), "删除后重载不可见");
        var missing = again.delete("s1", "a");
        assertTrue(missing.ok());
        assertNull(missing.task(), "重复删除返回空任务（不是错误）");
    }

    @Test
    void unreadableSessionFileLocksAllWrites(@TempDir Path dir) throws Exception {
        // 同名目录：Files.readString 必抛（跨平台确定性，无需 chmod）
        Files.createDirectory(dir.resolve("s1.json"));
        var store = new LoopTaskStore(dir);

        var created = store.create(task("s1", "a", 1));
        assertFalse(created.ok(), "读取失败必须拒绝 create");
        assertTrue(created.error().contains("读取失败"), created.error());
        assertTrue(store.list("s1").isEmpty(), "list 可返回空");
        assertNull(store.get("s1", "a"));
        assertTrue(Files.isDirectory(dir.resolve("s1.json")), "不得产生覆盖原路径的文件");

        assertFalse(store.update(task("s1", "a", 1)).ok(), "update 必须拒绝");
        assertFalse(store.apply("s1", "a", cur -> cur).ok(), "apply 必须拒绝");
        assertFalse(store.delete("s1", "a").ok(), "delete 必须拒绝（不假装不存在）");
        assertFalse(store.markRunning("s1", "a", 1).ok(), "mark 必须拒绝");

        // 其它会话不受影响；all() 跳过坏会话而不是把它当成空会话
        assertTrue(store.create(task("s2", "b", 2)).ok());
        var all = store.all();
        assertEquals(1, all.size(), "all() 只返回健康会话的任务");
        assertEquals("b", all.get(0).id());
    }

    @Test
    void applyComputesOnLatestTaskAndPersists() {
        var store = new LoopTaskStore();
        store.create(task("s1", "a", 100));

        var outcome = store.apply("s1", "a", cur -> cur.withPrompt("改后的提示", 200));

        assertTrue(outcome.ok());
        assertEquals("改后的提示", store.get("s1", "a").prompt());
        assertEquals(200, store.get("s1", "a").updatedAt());
        assertFalse(store.apply("s1", "missing", cur -> cur).ok(), "不存在返回错误");
        assertFalse(store.apply("s1", "a", cur -> null).ok(), "变更返回空是错误");
        assertFalse(store.apply("s1", "a", cur -> cur.withPrompt("", 300)).ok(),
            "变更抛异常映射为错误");
        assertEquals("改后的提示", store.get("s1", "a").prompt(), "失败不改内存");
    }

    @Test
    void writeFailuresRollBackAndSurfaceError(@TempDir Path dir) throws Exception {
        var store = new LoopTaskStore(dir);
        assertTrue(store.create(task("s1", "keep", 1)).ok());

        // 跨平台落盘失败注入：目标文件位置放非空目录，写入 move 必失败
        // s1 用于 update/delete/mark，s2 用于 create(new)
        Path target = dir.resolve("s1.json");
        Path target2 = dir.resolve("s2.json");
        Files.deleteIfExists(target);
        Files.deleteIfExists(target2);
        Path blocker = target.resolve("blocker");
        Path blocker2 = target2.resolve("blocker");
        Files.createDirectories(blocker.getParent());
        Files.writeString(blocker, "block");
        Files.createDirectories(blocker2.getParent());
        Files.writeString(blocker2, "block");
        try {
            var created = store.create(task("s2", "blocked", 2));
            assertFalse(created.ok(), "只读目录 create 必须失败");
            assertTrue(created.error().contains("落盘失败"));
            assertNull(store.get("s2", "blocked"), "create 失败必须回滚内存");

            var updated = store.update(store.get("s1", "keep").withPrompt("新提示", 3));
            assertFalse(updated.ok(), "只读目录 update 必须失败");
            assertEquals("提示-keep", store.get("s1", "keep").prompt(), "update 失败回滚");

            var deleted = store.delete("s1", "keep");
            assertFalse(deleted.ok(), "只读目录 delete 必须失败");
            assertNotNull(store.get("s1", "keep"), "delete 失败不得假装任务不存在");

            assertFalse(store.markRunning("s1", "keep", 9).ok(), "mark 失败必须返回错误");
            assertFalse(store.markFinished("s1", "keep", 9, LoopTask.SUCCESS, "",
                0, false, 9).ok(), "mark 失败必须返回错误");
        } finally {
            Files.deleteIfExists(blocker);
            Files.deleteIfExists(blocker2);
            Files.deleteIfExists(target);
            Files.deleteIfExists(target2);
        }
    }

    @Test
    void markRunningAndFinishedPersist(@TempDir Path dir) {
        var store = new LoopTaskStore(dir);
        store.create(task("s1", "a", 100));

        var running = store.markRunning("s1", "a", 300);
        assertTrue(running.ok());
        assertEquals(LoopTask.RUNNING, running.task().lastStatus());
        assertEquals(300, running.task().lastRunAt());

        var done = store.markFinished("s1", "a", 400, LoopTask.SUCCESS, "",
            500, true, 400);
        assertTrue(done.ok());
        var reloaded = new LoopTaskStore(dir).get("s1", "a");
        assertEquals(LoopTask.SUCCESS, reloaded.lastStatus());
        assertEquals(400, reloaded.lastRunAt());
        assertEquals(500, reloaded.nextRunAt());
        assertEquals("", reloaded.lastError());

        assertFalse(new LoopTaskStore(dir).markRunning("s1", "missing", 1).ok());
    }

    @Test
    void perSessionLimitIsTen() {
        var store = new LoopTaskStore();
        for (int i = 0; i < LoopTaskStore.MAX_PER_SESSION; i++) {
            assertTrue(store.create(task("s1", "t" + i, i)).ok());
        }
        var over = store.create(task("s1", "extra", 99));
        assertFalse(over.ok());
        assertTrue(over.error().contains("10"));
        assertEquals(LoopTaskStore.MAX_PER_SESSION, store.list("s1").size());
        assertTrue(store.create(task("s2", "t0", 1)).ok(), "其它会话不受影响");
    }

    @Test
    void globalLimitIsHundred() {
        var store = new LoopTaskStore();
        int created = 0;
        outer:
        for (int s = 0; s < 12; s++) {
            for (int i = 0; i < LoopTaskStore.MAX_PER_SESSION; i++) {
                var outcome = store.create(task("s" + s, "t" + i, s * 100L + i));
                if (!outcome.ok()) {
                    assertTrue(outcome.error().contains("100"), outcome.error());
                    break outer;
                }
                created++;
            }
        }
        assertEquals(LoopTaskStore.MAX_GLOBAL, created, "全局上限恰好 100");
        assertFalse(store.create(task("s12", "t0", 1)).ok());
    }

    @Test
    void allSeesSessionsNotYetLoaded(@TempDir Path dir) {
        var a = new LoopTaskStore(dir);
        for (int i = 0; i < LoopTaskStore.MAX_PER_SESSION; i++) {
            assertTrue(a.create(task("s1", "t" + i, i)).ok());
        }
        var b = new LoopTaskStore(dir);   // 新缓存：s1 尚未加载
        assertEquals(LoopTaskStore.MAX_PER_SESSION, b.all().size(), "all() 必须扫描磁盘");
        assertTrue(b.create(task("s2", "t0", 99)).ok(), "全局上限按磁盘+内存计数，不因未加载误判");
        assertEquals(LoopTaskStore.MAX_PER_SESSION + 1, b.all().size());
    }

    @Test
    void duplicateIdAndBlankSessionAreRejected() {
        var store = new LoopTaskStore();
        assertTrue(store.create(task("s1", "a", 1)).ok());
        var dup = store.create(task("s1", "a", 2));
        assertFalse(dup.ok());
        assertTrue(store.list(null).isEmpty());
        assertNull(store.get(null, "a"));
    }
}
