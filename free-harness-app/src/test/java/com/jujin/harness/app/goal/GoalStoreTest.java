package com.jujin.harness.app.goal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 会话目标：单槽、状态机、持久化往返、prompt 渲染。 */
class GoalStoreTest {

    @Test
    void createUpdatePauseResumeAchieveAndClear() {
        var store = new GoalStore();
        var created = store.create("sess_1", "完成茅台估值研究", "给出三档估值与结论");
        assertTrue(created.ok());
        var goal = created.goal();
        assertEquals(GoalStatus.PURSUING, goal.status());
        assertEquals("sess_1", goal.sessionId());
        assertEquals(1L, goal.version());

        assertFalse(store.create("sess_1", "第二个目标", "").ok(), "单会话单槽");

        var paused = store.update("sess_1", new GoalStore.Patch(GoalStatus.PAUSED,
            "已读完财报", "补一致预期", null, "等用户确认"));
        assertTrue(paused.ok());
        assertEquals(GoalStatus.PAUSED, paused.goal().status());
        assertEquals("已读完财报", paused.goal().progress());
        assertEquals(2L, paused.goal().version());

        assertFalse(store.update("sess_1", new GoalStore.Patch(GoalStatus.ACHIEVED,
            null, null, null, null)).ok(), "PAUSED 不能直接达到 ACHIEVED");

        var resumed = store.update("sess_1", new GoalStore.Patch(GoalStatus.PURSUING,
            null, null, null, null));
        assertTrue(resumed.ok());
        var achieved = store.update("sess_1", new GoalStore.Patch(GoalStatus.ACHIEVED,
            null, null, "三档估值已完成", "验证器通过"));
        assertTrue(achieved.ok());
        assertTrue(achieved.goal().terminal());
        assertFalse(store.update("sess_1", new GoalStore.Patch(null,
            "终态后不能再写", null, null, null)).ok());

        assertTrue(store.clear("sess_1"));
        assertNull(store.get("sess_1"));
        assertFalse(store.clear("sess_1"));
    }

    @Test
    void promptRendersAndTruncates() {
        var store = new GoalStore();
        var r = store.create("sess_1", "持续跟踪茅台", "每季度更新");
        store.update("sess_1", new GoalStore.Patch(null, "x".repeat(900), "看三季报",
            null, null));
        String prompt = store.get("sess_1").renderPrompt();
        assertTrue(prompt.contains("## 当前会话目标"));
        assertTrue(prompt.contains("持续跟踪茅台"));
        assertTrue(prompt.contains("每季度更新"));
        assertTrue(prompt.contains("下一步：看三季报"));
        assertTrue(prompt.contains("x".repeat(600) + "…"), "注入段按 600 字符裁剪");

        store.update("sess_1", new GoalStore.Patch(GoalStatus.ACHIEVED, null, null,
            "完成", "验收通过"));
        String done = store.get("sess_1").renderPrompt();
        assertTrue(done.contains("终态，只能清除"));
        assertFalse(done.contains("推进要求"));
    }

    @Test
    void persistsToDiskAndReloads(@TempDir Path dir) {
        var first = new GoalStore(dir);
        assertTrue(first.create("sess_9", "跨重启目标", "").ok());
        assertTrue(first.update("sess_9", new GoalStore.Patch(null, "进行中", null,
            null, null)).ok());

        var second = new GoalStore(dir);
        var loaded = second.get("sess_9");
        assertNotNull(loaded, "新实例应从磁盘恢复");
        assertEquals("跨重启目标", loaded.objective());
        assertEquals("进行中", loaded.progress());
        assertEquals(2L, loaded.version());

        assertTrue(second.clear("sess_9"));
        assertNull(new GoalStore(dir).get("sess_9"));
    }
}
