package com.jujin.harness.app.chat.subagent;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolReply;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task_start/task_wait/task_stop 工具面：参数、JSON、readOnly 与工具数。 */
class SubagentAsyncAbilityTest {

    private static Ability.Bindings bindings() {
        return Ability.Bindings.of(Map.of("sessionId", "s1", "account", "acc-1"));
    }

    private static SubagentAbility ability() {
        return new SubagentAbility((prompt, sessionId, accountId) ->
            SubagentResult.success("结论", 2, List.of("get_quote")));
    }

    private static ToolDef tool(SubagentAbility ability, String name) {
        return ability.tools(bindings()).stream()
            .filter(t -> t.name().equals(name)).findFirst()
            .orElseThrow(() -> new AssertionError("缺少工具: " + name));
    }

    private static JsonObject parse(String text) {
        return JsonUtils.parseObject(text);
    }

    @Test
    void exposesFourReadOnlyTools() {
        var tools = new SubagentAbility((p, s, a) ->
            SubagentResult.success("ok", 1, List.of())).tools(bindings());
        assertEquals(4, tools.size());
        for (var t : tools) {
            assertTrue(t.readOnly(), "子代理工具必须只读: " + t.name());
        }
        var wait = ability().tools(bindings()).stream()
            .filter(t -> t.name().equals("task_wait")).findFirst().orElseThrow();
        assertEquals(SubagentAbility.TASK_TIMEOUT_MS, wait.timeoutMs());
        assertEquals(200_000L, wait.timeoutMs());
    }

    @Test
    void startWaitStopRoundTrip() throws Exception {
        var ability = ability();
        String started = tool(ability, "task_start").execute(
            JsonUtils.parseObject("{\"prompt\":\"查一下茅台估值\"}"));
        var sbody = parse(started);
        String taskId = sbody.getString("taskId");
        assertNotNull(taskId);
        assertFalse(taskId.isBlank());
        assertEquals("queued", sbody.getString("status"));
        assertEquals("", sbody.getString("answer"));

        String waited = tool(ability, "task_wait").execute(JsonUtils.parseObject(
            "{\"task_id\":\"" + taskId + "\",\"timeout_seconds\":5}"));
        var wbody = parse(waited);
        assertEquals("success", wbody.getString("status"));
        assertEquals("结论", wbody.getString("answer"));
        assertEquals(2, wbody.getInt("turns"));
        assertEquals(List.of("get_quote"), wbody.getArray("tools").toList());
        assertEquals("", wbody.getString("error"));

        String stopped = tool(ability, "task_stop").execute(JsonUtils.parseObject(
            "{\"task_id\":\"" + taskId + "\"}"));
        assertEquals("success", parse(stopped).getString("status"), "终态 stop 幂等");
        assertTrue(taskId.equals(parse(stopped).getString("taskId")));
    }

    @Test
    void waitUnknownTaskFailsLoudly() throws Exception {
        var reply = tool(ability(), "task_wait").executeReply(JsonUtils.parseObject(
            "{\"task_id\":\"sub_missing\"}"));
        assertFalse(reply.ok());
        assertTrue(reply.text().contains("任务不存在"), reply.text());
    }

    @Test
    void validatesInputs() throws Exception {
        assertTrue(tool(ability(), "task_start").executeReply(JsonUtils.parseObject("{}"))
            .text().contains("prompt 不能为空"));
        assertTrue(tool(ability(), "task_start").executeReply(JsonUtils.parseObject(
            "{\"prompt\":\"" + "x".repeat(4001) + "\"}")).text().contains("4000"));
        assertTrue(tool(ability(), "task_wait").executeReply(JsonUtils.parseObject("{}"))
            .text().contains("task_id 不能为空"));
        assertTrue(tool(ability(), "task_stop").executeReply(JsonUtils.parseObject("{}"))
            .text().contains("task_id 不能为空"));
        var noSession = new SubagentAbility((p, s, a) ->
            SubagentResult.success("ok", 1, List.of()))
            .tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("task_start")).findFirst().orElseThrow();
        assertTrue(noSession.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"))
            .text().contains("缺少会话上下文"));
    }

    @Test
    void promptStartingWithBangIsAccepted() throws Exception {
        var ability = ability();
        var start = tool(ability, "task_start");
        String out = start.execute(JsonUtils.parseObject("{\"prompt\":\"!重要：查一下\"}"));
        var body = parse(out);
        assertFalse(body.getString("taskId").isBlank(), "以 ! 开头的合法 prompt 不得被当错误: " + out);
        assertEquals("queued", body.getString("status"));
    }

    @Test
    void synchronousTaskStillWorks() throws Exception {
        var reply = tool(ability(), "task").executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"));
        assertTrue(reply.ok());
        var body = parse(reply.text());
        assertEquals("success", body.getString("status"));
        assertEquals("结论", body.getString("answer"));
        assertEquals("", body.getString("taskId"));
    }

    @Test
    void taskStopRunningCancels() throws Exception {
        var ability = new SubagentAbility((prompt, sessionId, accountId) -> {
            try {
                Thread.sleep(3_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            return SubagentResult.success("late", 1, List.of());
        });
        var tools = ability.tools(bindings());
        var start = tools.stream().filter(t -> t.name().equals("task_start")).findFirst().orElseThrow();
        var stop = tools.stream().filter(t -> t.name().equals("task_stop")).findFirst().orElseThrow();
        String taskId = parse(start.execute(JsonUtils.parseObject("{\"prompt\":\"slow\"}")))
            .getString("taskId");

        String stopped = stop.execute(JsonUtils.parseObject("{\"task_id\":\"" + taskId + "\"}"));
        var body = parse(stopped);
        assertEquals("cancelled", body.getString("status"));
        assertTrue(body.getString("error").contains("取消") || body.getString("error").contains("中止"));
    }
}
