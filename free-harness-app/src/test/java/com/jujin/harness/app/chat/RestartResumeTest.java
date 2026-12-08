package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.approval.ApprovalRequest;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.ReviewGate;
import com.jujin.harness.agent.runner.ReviewPolicy;
import com.jujin.harness.agent.runner.TurnChat;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolRuntime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 重启续跑的端到端引擎路径：序列化 → 反序列化 → 批准 → 执行挂起批 → 出结论。
 *
 * <p>只绕过 ChatAgent 的容器装配，不绕过 AgentRunner/ToolRuntime/Codec 本身。
 */
class RestartResumeTest {

    private static final AgentSpec SPEC = AgentSpec.of("ag", "测试 Agent",
        List.of("test"), "完成任务", "给出结论");

    private static Ability ability(ToolDef... tools) {
        return new Ability() {
            @Override public String id() { return "test"; }
            @Override public String title() { return "T"; }
            @Override public String whenToUse() { return "W"; }
            @Override public List<ToolDef> tools(Bindings run) { return List.of(tools); }
        };
    }

    private static ToolDef writeTool() {
        return ToolDef.builder("write1").description("d")
            .executor(args -> "ran:write1").build();
    }

    /** 续跑后的最终回答轮；顺手记录工具结果是否已补进 messages。 */
    private static final class FinalChat implements TurnChat {
        List<Map<String, Object>> turnMessages = List.of();

        @Override
        public TurnReply turn(List<Map<String, Object>> messages, List<ToolDef> tools) {
            turnMessages = List.copyOf(messages);
            return new TurnReply("恢复后的结论", List.of(), null);
        }

        @Override
        public JsonObject structured(String systemPrompt, String userMessage) {
            return JsonUtils.parseObject("{\"met\":false}");
        }
    }

    @Test
    void restoredSuspensionCanResumeAfterApproval() throws Exception {
        var suspended = AgentRunner.Suspended.restore(
            List.of(
                Map.of("role", "system", "content", "sys"),
                Map.of("role", "user", "content", "做一下"),
                Map.of("role", "assistant", "tool_calls", List.of(
                    Map.of("id", "c1", "type", "function",
                        "function", Map.of("name", "write1", "arguments", "{}"))))),
            List.of(new AgentRunner.SuspendedCall("c1", "write1",
                JsonUtils.parseObject("{}"), AgentRunner.CallKind.TOOL,
                PermissionEngine.Decision.ASK, "owner=test readOnly=false")),
            List.of(new ApprovalRequest("c1", "write1", "{}",
                "owner=test readOnly=false", false, false)),
            "notes", List.of(), List.of(), false);

        // 模拟落盘再读回（重启）
        var restored = SuspensionCodec.fromJson(SuspensionCodec.toJson(suspended));
        assertNotNull(restored);

        var chat = new FinalChat();
        var runtime = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var registry = new AbilityRegistry(List.of(ability(writeTool())));
        var runner = new AgentRunner(chat, runtime, registry,
            new ReviewGate((v, e, s) -> ReviewPolicy.Review.fp()), AgentRunner.RunBudget.of(3));

        var report = runner.resume(SPEC, Ability.Bindings.NONE,
            new AgentRunner.Options("preamble", null, true), restored,
            Map.of("c1", ApprovalDecision.approve()));

        assertEquals(AgentRunner.StopReason.ANSWERED, report.reason());
        assertEquals("恢复后的结论", report.answer());
        assertTrue(report.toolsUsed().contains("write1"), "批准的挂起调用应真正执行");
        assertTrue(chat.turnMessages.stream().anyMatch(m ->
                "tool".equals(m.get("role")) && "ran:write1".equals(m.get("content"))),
            "续跑请求必须带上本次执行的 tool 消息: " + chat.turnMessages);
    }
}
