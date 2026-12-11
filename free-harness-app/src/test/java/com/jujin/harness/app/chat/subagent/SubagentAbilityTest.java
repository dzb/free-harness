package com.jujin.harness.app.chat.subagent;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolReply;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** task 工具：参数校验、成功/失败映射、只读与超时声明。 */
class SubagentAbilityTest {

    private static Ability.Bindings bindings() {
        return Ability.Bindings.of(java.util.Map.of(
            "sessionId", "s1", "account", "acc-1"));
    }

    private static ToolDef tool(SubagentRunner runner, String name) {
        return new SubagentAbility(runner).tools(bindings()).stream()
            .filter(t -> t.name().equals(name)).findFirst()
            .orElseThrow(() -> new AssertionError("缺少工具: " + name));
    }

    private static ToolDef task(SubagentRunner runner) {
        return tool(runner, "task");
    }

    @Test
    void successReturnsStructuredResult() throws Exception {
        var seen = new AtomicReference<String>();
        var seenAccount = new AtomicReference<String>();
        var tool = task((prompt, sessionId, accountId) -> {
            seen.set(prompt);
            seenAccount.set(accountId);
            return SubagentResult.success("茅台估值偏高", 2, List.of("get_valuation_history"));
        });

        String out = tool.execute(JsonUtils.parseObject("{\"prompt\":\"查一下茅台估值\"}"));

        var body = JsonUtils.parseObject(out);
        assertEquals("success", body.getString("status"));
        assertEquals("茅台估值偏高", body.getString("answer"));
        assertEquals(2, body.getInt("turns"));
        assertEquals(List.of("get_valuation_history"), body.getArray("tools").toList());
        assertEquals("查一下茅台估值", seen.get());
        assertEquals("acc-1", seenAccount.get(), "账户必须传给子代理");
    }

    @Test
    void toolIsReadOnlyWithBudget() {
        var tool = task((prompt, sessionId, accountId) -> SubagentResult.success("ok", 1, List.of()));
        assertTrue(tool.readOnly(), "task 只读：子代理不写父会话/数据");
        assertEquals(SubagentAbility.TASK_TIMEOUT_MS, tool.timeoutMs());
        assertEquals(200_000L, SubagentAbility.TASK_TIMEOUT_MS);
    }

    @Test
    void failureAndCancelledMapToToolError() throws Exception {
        var failing = task((prompt, sessionId, accountId) -> SubagentResult.failure("数据源不可用"));
        var reply = failing.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"));
        assertFalse(reply.ok());
        assertTrue(reply.text().contains("子代理未完成（failed）"), reply.text());
        assertTrue(reply.text().contains("数据源不可用"));

        var cancelled = task((prompt, sessionId, accountId) -> SubagentResult.cancelled("用户停止"));
        var cancelledReply = cancelled.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"));
        assertFalse(cancelledReply.ok());
        assertTrue(cancelledReply.text().contains("cancelled"));
    }

    @Test
    void validatesPromptAndSession() throws Exception {
        var tool = task((prompt, sessionId, accountId) -> SubagentResult.success("ok", 1, List.of()));
        assertTrue(tool.executeReply(JsonUtils.parseObject("{}")).text().contains("prompt 不能为空"));
        assertTrue(tool.executeReply(JsonUtils.parseObject("{\"prompt\":\"   \"}"))
            .text().contains("prompt 不能为空"));
        assertTrue(tool.executeReply(JsonUtils.parseObject(
            "{\"prompt\":\"" + "x".repeat(4001) + "\"}")).text().contains("4000"));

        var noSession = new SubagentAbility((p, s, a) -> SubagentResult.success("ok", 1, List.of()))
            .tools(Ability.Bindings.NONE).get(0);
        assertTrue(noSession.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"))
            .text().contains("缺少会话上下文"));
    }

    @Test
    void runnerExceptionBecomesToolError() throws Exception {
        var tool = task((prompt, sessionId, accountId) -> {
            throw new IllegalStateException("boom");
        });
        var reply = tool.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"));
        assertFalse(reply.ok());
        assertTrue(reply.text().contains("子代理调用失败"));
        assertTrue(reply.text().contains("boom"));
    }

    @Test
    void nullResultBecomesToolError() throws Exception {
        var tool = task((prompt, sessionId, accountId) -> null);
        var reply = tool.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"));
        assertFalse(reply.ok());
        assertEquals(ToolReply.error("子代理没有返回结果").text(), reply.text());
    }
}
