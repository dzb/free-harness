package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** GoalAbility：四个工具的真实执行与无审批策略。 */
class GoalAbilityTest {

    private static Ability.Bindings bindings() {
        return Ability.Bindings.of("sessionId", "sess_1");
    }

    @Test
    void toolsCreateReadUpdateAndClear() throws Exception {
        var store = new GoalStore();
        var ability = new GoalAbility(store);
        var tools = ability.tools(bindings());
        assertEquals(4, tools.size());

        assertEquals("当前会话没有目标。",
            tool(tools, "goal_get").execute(JsonUtils.parseObject("{}")));

        String created = tool(tools, "goal_create").execute(JsonUtils.parseObject(
            "{\"objective\":\"把估值研究做完\",\"success_criteria\":\"给出三档估值\"}"));
        assertTrue(created.contains("目标已创建"), created);
        assertTrue(created.contains("把估值研究做完"), created);

        String duplicate = tool(tools, "goal_create").execute(JsonUtils.parseObject(
            "{\"objective\":\"第二个\"}"));
        assertTrue(duplicate.contains("已存在目标"), duplicate);

        String updated = tool(tools, "goal_update").execute(JsonUtils.parseObject(
            "{\"progress\":\"已读完财报\",\"next_step\":\"补一致预期\"}"));
        assertTrue(updated.contains("目标已更新"), updated);
        assertEquals("已读完财报", store.get("sess_1").progress());

        assertTrue(tool(tools, "goal_get").execute(JsonUtils.parseObject("{}"))
            .contains("\"status\":\"pursuing\""));
        assertTrue(tool(tools, "goal_clear").execute(JsonUtils.parseObject("{}"))
            .contains("目标已清除"));
        assertNull(store.get("sess_1"));
    }

    @Test
    void invalidStatusAndNoSessionFailLoudly() throws Exception {
        var store = new GoalStore();
        var ability = new GoalAbility(store);
        var tools = ability.tools(bindings());
        store.create("sess_1", "测试", "");

        String bad = tool(tools, "goal_update").execute(JsonUtils.parseObject(
            "{\"status\":\"finished\"}"));
        assertTrue(bad.contains("未知目标状态"), bad);

        var noSession = ability.tools(Ability.Bindings.NONE);
        assertTrue(tool(noSession, "goal_get").execute(JsonUtils.parseObject("{}"))
            .contains("缺少会话上下文"));
    }

    @Test
    void autoAllowsOnlyGoalMetadataTools() {
        var ability = new GoalAbility(new GoalStore());
        assertTrue(ability.autoAllow("goal_update", false));
        assertTrue(ability.autoAllow("goal_get", true));
        assertFalse(ability.autoAllow("memory_write", false));
        assertFalse(ability.autoAllow("backfill_data", false));
    }

    private static com.jujin.harness.agent.tool.ToolDef tool(
            java.util.List<com.jujin.harness.agent.tool.ToolDef> tools, String name) {
        return tools.stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }
}
