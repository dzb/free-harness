package com.jujin.harness.agent.runner;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D2a-2 长尾契约（ToolDirectoryTest 之外）：
 * tool_invoke 只能执行 preflight=ALLOW 的工具；HEAVY/TRADE/需审批写一律拒绝且不执行。
 */
class ToolGovernanceDirectoryPhaseD2a2Test {

    private static final AgentSpec SPEC =
        AgentSpec.of("chat-like", "对话", List.of("core"), "", "");
    private static final List<String> EXECUTED = new ArrayList<>();

    @BeforeEach
    void reset() { EXECUTED.clear(); }

    private static ToolDef tool(String name, java.util.function.Consumer<ToolDef.Builder> c) {
        var b = ToolDef.builder(name).description("d");
        c.accept(b);
        return b.executor(args -> { EXECUTED.add(name); return "ran:" + name; }).build();
    }

    private static AbilityRegistry registry() {
        var core = new TestAbility("core", List.of(tool("visible_tool",
            ToolDef.Builder::readOnly)));
        var longTail = new TestAbility("longtail", List.of(
            tool("heavy_read", b -> { b.readOnly(); b.heavy(); }),
            tool("trade_tool", ToolDef.Builder::trade),
            tool("light_write", b -> { }),
            tool("light_read", ToolDef.Builder::readOnly)));
        return new AbilityRegistry(List.of(core, longTail));
    }

    private static ToolRuntime runtime(PermissionEngine.Rule... rules) {
        return new ToolRuntime(new PermissionEngine(List.of(rules),
            PermissionEngine.Decision.ALLOW));
    }

    private static ScriptedChat chat() { return new ScriptedChat(); }

    private static AgentRunner.RunReport run(ScriptedChat c, ToolRuntime rt) throws Exception {
        var runner = new AgentRunner(c, rt, registry(),
            new ReviewGate((v, e, s) -> ReviewPolicy.Review.fp()), AgentRunner.RunBudget.of(4));
        return runner.run(SPEC, Ability.Bindings.of(Map.of()), "任务",
            new AgentRunner.Options("preamble", null, false, null, null, "chat")
                .withToolDirectory());
    }

    private static String lastToolMessage(ScriptedChat chat, int turnIndex) {
        var msgs = chat.turnCalls.get(turnIndex).messages();
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if ("tool".equals(msgs.get(i).get("role")))
                return String.valueOf(msgs.get(i).get("content"));
        }
        return "";
    }

    private static void invokeAndAssertRejected(ToolRuntime rt, String tool, String why)
            throws Exception {
        var c = chat();
        c.turns.add(toolTurn("i-" + tool,
            "{\"tool\":\"" + tool + "\",\"args\":{\"x\":\"1\"}}"));
        c.turns.add(reply("done"));
        var r = run(c, rt);
        var result = lastToolMessage(c, 1);
        assertTrue(result.contains("不能经 tool_invoke 执行") || result.contains("需要审批")
            || result.contains("被拒绝"), why + ": " + result);
        assertFalse(EXECUTED.contains(tool), why + " — executor 不得被调用");
        assertFalse(r.toolsUsed().contains(tool), why + " — 不得进执行账本");
    }

    @Test
    void heavyReadIsNotReachableThroughInvoke() throws Exception {
        invokeAndAssertRejected(runtime(), "heavy_read", "HEAVY readOnly 必须拒绝");
    }

    @Test
    void tradeIsNotReachableThroughInvoke() throws Exception {
        invokeAndAssertRejected(runtime(), "trade_tool", "TRADE 必须拒绝");
    }

    @Test
    void tradeCannotBeAllowedByUserRuleThroughInvoke() throws Exception {
        var rt = runtime(PermissionEngine.Rule.of("allow-trade", "trade_tool",
            PermissionEngine.Decision.ALLOW, 10, "用户放行"));
        invokeAndAssertRejected(rt, "trade_tool", "用户 ALLOW 也不得让 tool_invoke 执行 TRADE");
    }

    @Test
    void lightWriteNeedingApprovalIsRejected() throws Exception {
        invokeAndAssertRejected(runtime(), "light_write", "需审批写不得经 tool_invoke 绕过");
    }

    @Test
    void lightReadOnlyStillExecutes() throws Exception {
        var c = chat();
        c.turns.add(toolTurn("ok", "{\"tool\":\"light_read\"}"));
        c.turns.add(reply("done"));
        var r = run(c, runtime());

        var result = lastToolMessage(c, 1);
        assertTrue(result.contains("[light_read] ran:light_read"), result);
        assertTrue(EXECUTED.contains("light_read"));
        assertTrue(r.toolsUsed().contains("light_read"));
        assertFalse(r.toolsUsed().contains("tool_invoke"));
    }

    // ── 夹具 ────────────────────────────────────────────────

    private record TestAbility(String id, List<ToolDef> defs) implements Ability {
        @Override public String title() { return id; }
        @Override public String whenToUse() { return "when " + id; }
        @Override public List<ToolDef> tools(Bindings run) { return defs; }
    }

    private record TurnCall(List<Map<String, Object>> messages, List<ToolDef> tools) { }

    private static final class ScriptedChat implements TurnChat {
        final Deque<TurnReply> turns = new ArrayDeque<>();
        final List<TurnCall> turnCalls = new ArrayList<>();

        @Override public TurnReply turn(List<Map<String, Object>> messages, List<ToolDef> tools) {
            turnCalls.add(new TurnCall(List.copyOf(messages), List.copyOf(tools)));
            return turns.removeFirst();
        }

        @Override public JsonObject structured(String systemPrompt, String userMessage) {
            return JsonUtils.parseObject("{\"met\":false}");
        }
    }

    private static TurnChat.TurnReply reply(String content) {
        return new TurnChat.TurnReply(content, List.of(), null);
    }

    private static TurnChat.TurnReply toolTurn(String id, String argsJson) {
        return new TurnChat.TurnReply(null,
            List.of(new TurnChat.ToolCall(id, "tool_invoke",
                JsonUtils.parseObject(argsJson))), null);
    }
}
