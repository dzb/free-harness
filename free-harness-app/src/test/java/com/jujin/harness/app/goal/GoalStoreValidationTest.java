package com.jujin.harness.app.goal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** GoalStore 的 validation 槽：默认关闭、原子落盘、clear 级联、坏数据回落。 */
class GoalStoreValidationTest {

    @TempDir
    Path dir;

    private GoalStore store() { return new GoalStore(dir); }

    @Test
    void defaultsDisabledAndPersistsAtomically() {
        var store = store();
        store.create("s1", "目标", "");
        assertEquals(GoalValidation.disabled(), store.getValidation("s1"));

        var written = store.updateValidation("s1", v -> v
            .withConfig(true, GoalValidation.Kind.BUILD, "sub", 60)
            .withResult("passed", "ok", 1L, 2L));
        assertTrue(written.ok());

        var reloaded = store();
        var v = reloaded.getValidation("s1");
        assertTrue(v.enabled());
        assertEquals(GoalValidation.Kind.BUILD, v.kind());
        assertEquals("sub", v.cwd());
        assertEquals("passed", v.lastStatus());
    }

    @Test
    void updateKeepsGoalAndAuto() {
        var store = store();
        store.create("s1", "目标", "");
        store.setAuto("s1", GoalAutoState.disabled().enabledNow(1L, 1L));

        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));

        var reloaded = store();
        assertEquals("目标", reloaded.get("s1").objective());
        assertTrue(reloaded.getAuto("s1").enabled(), "validation 写入不得丢 auto");
    }

    @Test
    void clearCascadesAndBadFileFallsBackDisabled() throws Exception {
        var store = store();
        store.create("s1", "目标", "");
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        assertTrue(store.clear("s1"));
        assertFalse(store.getValidation("s1").enabled());

        Files.writeString(dir.resolve("bad.json"),
            "{\"objective\":\"x\",\"validation\":{\"enabled\":true,\"kind\":\"nope\"}}",
            StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("corrupt.json"), "{not json", StandardCharsets.UTF_8);
        assertNull(store().get("corrupt"));
        assertFalse(store().getValidation("bad").enabled(), "坏 validation 回落 disabled");
    }

    @Test
    void setValidationRequiresGoal() {
        assertFalse(store().setValidation("missing", GoalValidation.disabled()).ok());
    }

    @Test
    void casUpdateRejectsStaleVersionAndDifferentGoal() {
        var store = store();
        store.create("s1", "目标", "");
        var goal = store.get("s1");

        var ok = store.update("s1", new GoalStore.Patch(null, "进展", null, null, null),
            goal.id(), goal.version());
        assertTrue(ok.ok());
        assertEquals(2L, store.get("s1").version());

        var stale = store.update("s1", new GoalStore.Patch(GoalStatus.ACHIEVED, null, null, null,
            null), goal.id(), goal.version());
        assertFalse(stale.ok());
        assertTrue(stale.error().contains("已被修改或替换"), stale.error());
        assertEquals(GoalStatus.PURSUING, store.get("s1").status());
        assertEquals(2L, store.get("s1").version(), "CAS 失败不得写入");

        var wrongId = store.update("s1", new GoalStore.Patch(GoalStatus.ACHIEVED, null, null, null,
            null), "g-other", 2L);
        assertFalse(wrongId.ok());
        assertEquals(GoalStatus.PURSUING, store.get("s1").status());
    }

    @Test
    void casValidationDoesNotLeakToRecreatedGoal() {
        var store = store();
        store.create("s1", "目标", "");
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        var old = store.get("s1");
        store.clear("s1");
        store.create("s1", "新目标", "");

        var stale = store.updateValidationIfCurrent("s1", old.id(), old.version(),
            v -> v.withResult("passed", "旧结果", 1L, 2L));

        assertFalse(stale.ok());
        var fresh = store.getValidation("s1");
        assertFalse(fresh.enabled(), "recreate 后 validation 默认关闭");
        assertEquals("", fresh.lastStatus(), "旧验证结果不得写到新目标");
    }
}
