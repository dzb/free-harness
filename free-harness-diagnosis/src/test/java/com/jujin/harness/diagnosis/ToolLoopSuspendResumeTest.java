package com.jujin.harness.diagnosis;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.LlmClient.ToolExecutor;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;


/**
 * 工具循环挂起/恢复 — LlmClientDefault 的 runToolLoop（scripted sendAttempt，无 HTTP）。
 *
 * <p>剧本：第 1 轮模型要调工具（executor 抛审批挂起）→ ChatSuspendedException
 * 携带对话状态；恢复后复用原 call id 续跑，第 2 轮模型直接给最终回答。
 * 挂起与恢复之间**不发一次新请求**（挂起发生在 executor，不产生额外上游调用）。
 */
class ToolLoopSuspendResumeTest {

    /** 脚本化 LLM — 按序返回预设响应，记录每次收到的请求体。 */
    private static class ScriptedLlm extends LlmClientDefault {
        final Deque<String> responses = new ArrayDeque<>();
        final List<String> requestBodies = new ArrayList<>();

        ScriptedLlm() { super("k", "http://localhost:1", "test-model", 1024); }

        void script(String... rawBodies) {
            responses.addAll(List.of(rawBodies));
        }

        @Override
        protected Message sendAttempt(String body) {
            requestBodies.add(body);
            String next = responses.poll();
            if (next == null) throw new AssertionError("脚本耗尽——意外的上游调用");
            var json = JsonUtils.parseObject(next);
            var choices = json.getArray("choices");
            return new Message(choices.getObject(0).getObject("message"));
        }
    }

    private static final String TOOL_CALLS_1ST = """
        {"choices":[{"message":{"role":"assistant","content":"",
          "tool_calls":[{"id":"call-1","type":"function",
            "function":{"name":"mcp_x_echo","arguments":"{\\"text\\":\\"你好\\"}"}}]}}]}""";

    private static final String FINAL_ANSWER = """
        {"choices":[{"message":{"role":"assistant","content":"{\\"reply\\":\\"工具说：你好\\"}"}}]}""";

    private static ToolDef echoTool() {
        return ToolDef.builder("mcp_x_echo").description("d")
            .executor(args -> "echo:" + args.getString("text")).build();
    }

    @Test
    void suspendCarriesConversationState() throws Exception {
        var llm = new ScriptedLlm();
        llm.script(TOOL_CALLS_1ST);   // 只剧本第一轮——挂起不应再请求上游

        var pend = new com.jujin.harness.agent.tool.ToolRuntime.PendingApprovalException(
            "mcp_x_echo", JsonUtils.parseObject("{\"text\":\"你好\"}"), "owner 拦截");
        ToolDef tool = echoTool();
        ToolExecutor suspending = (name, args) -> { throw pend; };

        var ex = assertThrows(LlmClient.ChatSuspendedException.class,
            () -> llm.chatWithTools("sys", "用户问好", List.of(tool), suspending, 3));

        assertEquals("call-1", ex.toolCallId);
        assertEquals("mcp_x_echo", ex.toolName);
        // 消息状态：system + user + assistant(tool_calls) = 3 条
        assertEquals(3, ex.messages.size());
        assertEquals("assistant", ex.messages.get(2).get("role"));
        assertNotNull(((Map<?, ?>) ex.messages.get(2)).get("tool_calls"));
        assertEquals(1, llm.requestBodies.size(), "挂起点之后不得再发上游请求");
    }

    @Test
    void resumeReusesOriginalCallIdAndFinishes() throws Exception {
        var llm = new ScriptedLlm();
        llm.script(TOOL_CALLS_1ST);          // 挂起前的第一轮
        llm.script(FINAL_ANSWER);            // 恢复后的最终回答

        ToolDef tool = echoTool();
        // tool.execute 声明受检异常 → 预先执行拿结果（内容与恢复路径一致）
        String preExecuted = tool.execute(JsonUtils.parseObject("{\"text\":\"你好\"}"));

        // —— 第一次调用：挂起 ——
        var pend = new com.jujin.harness.agent.tool.ToolRuntime.PendingApprovalException(
            "mcp_x_echo", JsonUtils.parseObject("{\"text\":\"你好\"}"), "owner 拦截");
        ToolExecutor suspending = (name, args) -> { throw pend; };
        var ex = assertThrows(LlmClient.ChatSuspendedException.class,
            () -> llm.chatWithTools("sys", "用户问好", List.of(tool), suspending, 3));

        // —— 批准：复用原 call id 追加 tool 消息，续跑 ——
        List<Map<String, Object>> messages = new ArrayList<>(ex.messages);
        messages.add(Map.of("role", "tool", "tool_call_id", ex.toolCallId,
            "content", preExecuted));

        JsonObject result = llm.chatWithToolsResume(messages, List.of(tool),
            (name, args) -> "不应被再次调用", 3);

        assertEquals("工具说：你好", result.getString("reply"));
        assertEquals(2, llm.requestBodies.size(), "恢复只发一次上游请求");
        // 原 tool_call id 复用：第二次请求体里含 "call-1" 的 tool 结果
        assertTrue(llm.requestBodies.get(1).contains("call-1"),
            "恢复请求必须复用原 tool_call id（防决策失配）");
        assertTrue(llm.requestBodies.get(1).contains("echo:你好"),
            "tool 结果消息必须在续跑请求里");
    }

    @Test
    void denyPathAppendsRejectionText() throws Exception {
        var llm = new ScriptedLlm();
        llm.script(TOOL_CALLS_1ST);
        llm.script("""
            {"choices":[{"message":{"role":"assistant","content":"{\\"reply\\":\\"好的，不查了\\"}"}}]}""");

        ToolDef tool = echoTool();
        ToolExecutor suspending = (name, args) -> {
            throw new com.jujin.harness.agent.tool.ToolRuntime.PendingApprovalException(
                name, args, "owner 拦截");
        };
        var ex = assertThrows(LlmClient.ChatSuspendedException.class,
            () -> llm.chatWithTools("sys", "问好", List.of(tool), suspending, 3));

        List<Map<String, Object>> messages = new ArrayList<>(ex.messages);
        messages.add(Map.of("role", "tool", "tool_call_id", ex.toolCallId,
            "content", "用户拒绝执行该工具: mcp_x_echo"));
        JsonObject result = llm.chatWithToolsResume(messages, List.of(tool),
            (name, args) -> "不该被再次调用", 3);
        assertEquals("好的，不查了", result.getString("reply"));
        assertTrue(llm.requestBodies.get(1).contains("用户拒绝执行该工具"));
    }
}
