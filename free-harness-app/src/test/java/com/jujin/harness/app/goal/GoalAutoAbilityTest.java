package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** goal_auto：参数校验、审批硬闸、策略落库与 goal_get 暴露。 */
class GoalAutoAbilityTest {

    private static ToolDef tool(GoalAbility ability, String name) {
        return ability.tools(Ability.Bindings.of("sessionId", "s1")).stream()
            .filter(t -> t.name().equals(name))
            .findFirst()
            .orElseThrow(() -> new AssertionError("缺少工具: " + name));
    }

    @Test
    void writesPolicyWithValidationAndHardApproval() throws Exception {
        var store = new GoalStore();
        store.create("s1", "把研究做完", "给出结论");
        var ability = new GoalAbility(store);
        var auto = tool(ability, "goal_auto");

        assertEquals(6, ability.tools(Ability.Bindings.of("sessionId", "s1")).size());
        assertTrue(auto.alwaysAsk(), "启动后台自动推进必须每次人工确认");
        assertFalse(ability.autoAllow("goal_auto", false), "不得进入免审白名单");

        assertTrue(auto.execute(JsonUtils.parseObject("{\"interval_minutes\":5}"))
            .contains("enabled 必填"));
        assertTrue(auto.execute(JsonUtils.parseObject(
            "{\"enabled\":true,\"interval_minutes\":0}")).contains("1-1440"));
        assertTrue(auto.execute(JsonUtils.parseObject(
            "{\"enabled\":true,\"max_rounds\":101}")).contains("1-100"));
        assertTrue(auto.execute(JsonUtils.parseObject(
            "{\"enabled\":true,\"max_duration_minutes\":-1}")).contains("0-10080"));

        String enabled = auto.execute(JsonUtils.parseObject(
            "{\"enabled\":true,\"interval_minutes\":10,\"max_rounds\":3,"
                + "\"max_duration_minutes\":30}"));
        assertTrue(enabled.contains("已开启"), enabled);
        var state = store.getAuto("s1");
        assertTrue(state.enabled());
        assertEquals(600_000, state.intervalMs());
        assertEquals(3, state.maxRounds());
        assertEquals(30 * 60_000L, state.maxDurationMs());
        assertEquals(0, state.roundsUsed());
        assertTrue(state.nextRunAt() > 0, "开启后立即到期一次");
        assertTrue(store.getAuto("s1").lastGoalVersion() > 0);

        String listed = tool(ability, "goal_get").execute(JsonUtils.parseObject("{}"));
        assertTrue(listed.contains("\"auto\""), listed);
        assertTrue(listed.contains("\"enabled\":true"), listed);

        String disabled = auto.execute(JsonUtils.parseObject("{\"enabled\":false}"));
        assertTrue(disabled.contains("已停止"), disabled);
        assertFalse(store.getAuto("s1").enabled());
        assertEquals(0, store.getAuto("s1").nextRunAt());
    }

    @Test
    void requiresExistingGoal() throws Exception {
        var store = new GoalStore();
        var ability = new GoalAbility(store);
        String out = tool(ability, "goal_auto").execute(JsonUtils.parseObject("{\"enabled\":true}"));
        assertTrue(out.contains("没有目标"), out);
        assertFalse(store.getAuto("s1").enabled());
    }

    @Test
    void missingSessionFailsLoudly() throws Exception {
        var ability = new GoalAbility(new GoalStore());
        var tool = ability.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("goal_auto")).findFirst().orElseThrow();
        assertTrue(tool.execute(JsonUtils.parseObject("{\"enabled\":true}"))
            .contains("缺少会话上下文"));
    }
}
