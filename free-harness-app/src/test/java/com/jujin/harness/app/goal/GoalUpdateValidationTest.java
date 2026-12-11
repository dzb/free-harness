package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.goal.validate.GoalValidationService;
import com.jujin.harness.app.goal.validate.GoalValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** goal_update 达成闸门 + goal_validate 工具。 */
class GoalUpdateValidationTest {

    @TempDir
    Path dir;

    private static Ability.Bindings bindings() {
        return Ability.Bindings.of(Map.of("sessionId", "s1"));
    }

    private static ToolDef tool(GoalAbility ability, String name) {
        return ability.tools(bindings()).stream()
            .filter(t -> t.name().equals(name)).findFirst()
            .orElseThrow(() -> new AssertionError("缺少工具: " + name));
    }

    private GoalStore store() {
        var store = new GoalStore(dir);
        store.create("s1", "目标", "验收");
        return store;
    }

    private GoalValidationService service(GoalStore store, boolean global,
                                          GoalValidator validator) {
        return new GoalValidationService(store, validator, global, dir.toString(), 1);
    }

    private GoalAbility ability(GoalStore store, GoalValidationService service) {
        return new GoalAbility(store, null, service);
    }

    private String achieve(ToolDef update) throws Exception {
        return update.execute(JsonUtils.parseObject("{\"status\":\"achieved\"}"));
    }

    @Test
    void passedValidationLetsGoalBecomeAchieved() throws Exception {
        var store = store();
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        var calls = new AtomicInteger();
        var ability = ability(store, service(store, true,
            (k, cwd, root, t) -> { calls.incrementAndGet();
                return new GoalValidator.Result(true, false, "ok", 5); }));

        String out = achieve(tool(ability, "goal_update"));

        assertEquals(1, calls.get());
        var body = JsonUtils.parseObject(out);
        assertEquals("achieved", body.getObject("goal").getString("status"));
        assertEquals(GoalStatus.ACHIEVED, store.get("s1").status());
    }

    @Test
    void failedValidationKeepsStatusAndVersion() throws Exception {
        var store = store();
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        var ability = ability(store, service(store, true,
            (k, cwd, root, t) -> new GoalValidator.Result(false, false, "测试挂了", 5)));

        var reply = tool(ability, "goal_update").executeReply(
            JsonUtils.parseObject("{\"status\":\"achieved\"}"));

        assertFalse(reply.ok());
        assertTrue(reply.text().contains("验证未通过"), reply.text());
        assertTrue(reply.text().contains("测试挂了"), reply.text());
        var goal = store.get("s1");
        assertEquals(GoalStatus.PURSUING, goal.status());
        assertEquals(1L, goal.version(), "失败时 status/version 都必须不变");
    }

    @Test
    void timeoutKeepsGoalUnchanged() throws Exception {
        var store = store();
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        var ability = ability(store, service(store, true,
            (k, cwd, root, t) -> new GoalValidator.Result(false, true, "超时", 30_000)));

        var reply = tool(ability, "goal_update").executeReply(
            JsonUtils.parseObject("{\"status\":\"achieved\"}"));

        assertFalse(reply.ok());
        assertEquals(GoalStatus.PURSUING, store.get("s1").status());
        assertEquals(1L, store.get("s1").version());
    }

    @Test
    void nonPursuingGoalSkipsValidation() throws Exception {
        var store = store();
        store.update("s1", new GoalStore.Patch(GoalStatus.PAUSED, null, null, null, "暂停"));
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        var calls = new AtomicInteger();
        var ability = ability(store, service(store, true,
            (k, cwd, root, t) -> { calls.incrementAndGet();
                return new GoalValidator.Result(true, false, "ok", 5); }));

        var reply = tool(ability, "goal_update").executeReply(
            JsonUtils.parseObject("{\"status\":\"achieved\"}"));

        assertEquals(0, calls.get(), "非 pursuing 不跑验证");
        assertFalse(reply.ok(), "PAUSED 不能直接 achieved（状态机拒绝）");
        assertEquals(GoalStatus.PAUSED, store.get("s1").status());
    }

    @Test
    void globalOffSkipsValidation() throws Exception {
        var store = store();
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        var calls = new AtomicInteger();
        var ability = ability(store, service(store, false,
            (k, cwd, root, t) -> { calls.incrementAndGet();
                return new GoalValidator.Result(false, false, "should not run", 5); }));

        achieve(tool(ability, "goal_update"));

        assertEquals(0, calls.get());
        assertEquals(GoalStatus.ACHIEVED, store.get("s1").status());
    }

    @Test
    void goalValidateConfiguresAndRequiresGlobalSwitch() throws Exception {
        var store = store();
        var globalOff = ability(store, service(store, false,
            (k, cwd, root, t) -> new GoalValidator.Result(true, false, "ok", 5)));
        var off = tool(globalOff, "goal_validate").executeReply(
            JsonUtils.parseObject("{\"enabled\":true}"));
        assertFalse(off.ok());
        assertTrue(off.text().contains("未全局启用"), off.text());

        var on = ability(store, service(store, true,
            (k, cwd, root, t) -> new GoalValidator.Result(true, false, "ok", 5)));
        String out = tool(on, "goal_validate").execute(JsonUtils.parseObject(
            "{\"enabled\":true,\"kind\":\"build\",\"cwd\":\"sub\",\"timeout_seconds\":60}"));
        var body = JsonUtils.parseObject(out).getObject("validation");
        assertTrue(body.getBoolean("enabled"));
        assertEquals("build", body.getString("kind"));
        assertEquals("sub", body.getString("cwd"));
        assertEquals(60, body.getInt("timeoutSeconds"));
        assertTrue(store.getValidation("s1").enabled());

        var absolute = tool(on, "goal_validate").executeReply(JsonUtils.parseObject(
            "{\"enabled\":true,\"cwd\":\"" + dir.toAbsolutePath() + "\"}"));
        assertFalse(absolute.ok());
        var badTimeout = tool(on, "goal_validate").executeReply(JsonUtils.parseObject(
            "{\"enabled\":true,\"timeout_seconds\":10}"));
        assertFalse(badTimeout.ok());
    }

    @Test
    void goalValidateIsAlwaysAskAndNotAutoAllowed() {
        var store = store();
        var ability = ability(store, service(store, true,
            (k, cwd, root, t) -> new GoalValidator.Result(true, false, "ok", 5)));
        var validate = tool(ability, "goal_validate");
        assertTrue(validate.alwaysAsk(), "goal_validate 必须逐次审批");
        assertFalse(validate.readOnly(), "goal_validate 是写工具");
        assertEquals(5_000L, validate.timeoutMs());
        assertFalse(ability.autoAllow("goal_validate", false));
        assertFalse(ability.autoAllow("goal_auto", false));
        assertTrue(ability.autoAllow("goal_update", false));
    }

    @Test
    void goalGetExposesValidation() throws Exception {
        var store = store();
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        var ability = ability(store, service(store, true,
            (k, cwd, root, t) -> new GoalValidator.Result(true, false, "ok", 5)));

        String out = tool(ability, "goal_get").execute(JsonUtils.parseObject("{}"));
        var validation = JsonUtils.parseObject(out).getObject("validation");
        assertTrue(validation.getBoolean("enabled"));
        assertEquals("test", validation.getString("kind"));
    }

    @Test
    void goalUpdateTimeoutAllowsLongValidation() {
        var store = store();
        var ability = ability(store, service(store, true,
            (k, cwd, root, t) -> new GoalValidator.Result(true, false, "ok", 5)));
        assertEquals(620_000L, tool(ability, "goal_update").timeoutMs());
    }

    @Test
    void clearAndRecreateDuringValidationIsFailClosed() throws Exception {
        var store = store();
        store.updateValidation("s1", v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var ability = ability(store, service(store, true,
            (k, cwd, root, t) -> {
                entered.countDown();
                try {
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new GoalValidator.Result(true, false, "ok", 5);
            }));

        var reply = new java.util.concurrent.atomic.AtomicReference<com.jujin.harness.agent.tool.ToolReply>();
        var thread = new Thread(() -> {
            try {
                reply.set(tool(ability, "goal_update").executeReply(
                    JsonUtils.parseObject("{\"status\":\"achieved\"}")));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        thread.start();
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));

        // 验证进行中：用户清除并重建同名会话目标
        store.clear("s1");
        store.create("s1", "新目标", "");
        release.countDown();
        thread.join(5_000);

        assertFalse(reply.get().ok(), "旧目标验证通过后不得把新目标置 achieved");
        var fresh = store.get("s1");
        assertEquals("新目标", fresh.objective());
        assertEquals(GoalStatus.PURSUING, fresh.status());
        assertEquals(1L, fresh.version(), "新目标不得被旧 CAS 更新");
        assertEquals("", store.getValidation("s1").lastStatus(),
            "旧验证结果不得写到新目标");
    }
}
