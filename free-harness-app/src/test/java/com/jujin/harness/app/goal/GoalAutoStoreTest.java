package com.jujin.harness.app.goal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** GoalStore 的 auto 侧：默认、持久化、保留、清除与失败可见。 */
class GoalAutoStoreTest {

    private static final long NOW = 1_700_000_000_000L;

    @Test
    void autoDefaultsToDisabledAndPersistsAcrossReload(@TempDir Path dir) {
        var store = new GoalStore(dir);
        assertTrue(store.create("s1", "目标", "").ok());
        assertFalse(store.getAuto("s1").enabled(), "默认 disabled");

        var enabled = GoalAutoState.disabled().enabledNow(NOW, 1L);
        assertTrue(store.setAuto("s1", enabled).ok());

        var reloaded = new GoalStore(dir);
        var auto = reloaded.getAuto("s1");
        assertTrue(auto.enabled());
        assertEquals(NOW, auto.nextRunAt());
        assertEquals("目标", reloaded.get("s1").objective());
    }

    @Test
    void goalUpdatePreservesAuto(@TempDir Path dir) {
        var store = new GoalStore(dir);
        store.create("s1", "目标", "");
        store.setAuto("s1", GoalAutoState.disabled().enabledNow(NOW, 1L));

        assertTrue(store.update("s1", new GoalStore.Patch(null, "进度", null, null, null)).ok());

        var reloaded = new GoalStore(dir);
        assertTrue(reloaded.getAuto("s1").enabled(), "goal update 必须保留 auto");
        assertEquals(2L, reloaded.get("s1").version());
    }

    @Test
    void createAndClearResetAuto(@TempDir Path dir) {
        var store = new GoalStore(dir);
        store.create("s1", "旧目标", "");
        store.setAuto("s1", GoalAutoState.disabled().enabledNow(NOW, 1L));

        assertTrue(store.clear("s1"));
        assertFalse(store.getAuto("s1").enabled(), "clear 一起清理 auto");
        assertFalse(new GoalStore(dir).getAuto("s1").enabled());

        assertTrue(store.create("s1", "新目标", "").ok());
        assertFalse(store.getAuto("s1").enabled(), "create 不继承旧 auto");
        assertFalse(new GoalStore(dir).getAuto("s1").enabled());
    }

    @Test
    void setAutoRequiresGoalAndUpdateAutoIsPersisted() {
        var store = new GoalStore();
        var noGoal = store.setAuto("s1", GoalAutoState.disabled());
        assertFalse(noGoal.ok());
        assertTrue(noGoal.error().contains("没有目标"));

        store.create("s1", "目标", "");
        var updated = store.updateAuto("s1", cur -> cur.enabledNow(NOW, 1L));
        assertTrue(updated.ok());
        assertTrue(updated.auto().enabled());

        var bumped = store.updateAuto("s1", cur -> new GoalAutoState(cur.enabled(),
            cur.intervalMs(), cur.maxRounds(), cur.roundsUsed() + 1, cur.maxDurationMs(),
            cur.startedAt(), cur.deadlineAt(), cur.nextRunAt(), NOW, cur.consecutiveErrors(),
            cur.maxConsecutiveErrors(), cur.stagnantRounds(), cur.maxStagnantRounds(),
            cur.lastGoalVersion(), cur.lastStatus(), cur.lastError()));
        assertTrue(bumped.ok());
        assertEquals(1, store.getAuto("s1").roundsUsed());

        assertFalse(store.updateAuto("s1", cur -> null).ok(), "变更返回空是错误");
        assertFalse(store.updateAuto("missing", cur -> cur).ok());
    }

    @Test
    void allScansGoalsOnDisk(@TempDir Path dir) {
        var a = new GoalStore(dir);
        a.create("s1", "目标一", "");
        a.create("s2", "目标二", "");
        a.setAuto("s2", GoalAutoState.disabled().enabledNow(NOW, 1L));

        var b = new GoalStore(dir);
        var goals = b.all();
        assertEquals(2, goals.size(), "启动扫描必须看到所有目标");
        assertTrue(b.getAuto("s2").enabled(), "all() 也要把 auto 一并加载");
    }

    @Test
    void setAutoFailureIsVisibleAndRollsBack(@TempDir Path dir) throws Exception {
        var store = new GoalStore(dir);
        assertTrue(store.create("s1", "目标", "").ok());

        assumeTrue(Files.getFileStore(dir)
            .supportsFileAttributeView(PosixFileAttributeView.class), "需要 POSIX 文件系统");
        var perms = Files.getPosixFilePermissions(dir);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeTrue(!Files.isWritable(dir), "目录仍可写（如 root），跳过");
            var failed = store.setAuto("s1", GoalAutoState.disabled().enabledNow(NOW, 1L));
            assertFalse(failed.ok(), "落盘失败必须返回错误");
            assertTrue(failed.error().contains("落盘失败"));
            assertFalse(store.getAuto("s1").enabled(), "失败必须回滚缓存");
        } finally {
            Files.setPosixFilePermissions(dir, perms);
        }
    }
}
