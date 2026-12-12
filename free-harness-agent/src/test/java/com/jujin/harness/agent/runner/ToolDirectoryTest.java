package com.jujin.harness.agent.runner;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolRuntime;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 长尾工具目录（tool_search / tool_invoke）— 研究型对话对工具面外能力的安全可达性。
 */
class ToolDirectoryTest {

    private static final AgentSpec SPEC =
        AgentSpec.of("chat-like", "对话", List.of("core"), "", "");

    @org.junit.jupiter.api.BeforeEach
    void resetExecuted() { EXECUTED.clear(); }

    @Test
    void searchFindsLongTailToolAndMarksItIndirect() throws Exception {
        var c = new ScriptedChat();
        c.turns.add(toolTurn("s1", "tool_search", "{\"query\":\"回测\"}"));
        c.turns.add(reply("done"));
        var r = run(c);

        assertEquals(AgentRunner.StopReason.ANSWERED, r.reason());
        // 工具面里挂了目录入口（而非长尾工具本身）
        var exposed = c.turnCalls.get(0).tools().stream().map(ToolDef::name).toList();
        assertTrue(exposed.contains("tool_search"));
        assertTrue(exposed.contains("tool_invoke"));
        assertFalse(exposed.contains("run_backtest_like"), "长尾工具不应直接进工具面");
        // 搜索结果带 name / direct=false
        var result = lastToolMessage(c, 1);
        assertTrue(result.contains("run_backtest_like"), () -> "应检索到长尾工具: " + result);
        assertTrue(result.contains("\"direct\":false"), () -> "应标记为需 tool_invoke: " + result);
    }

    @Test
    void invokeExecutesReadOnlyLongTailTool() throws Exception {
        var c = new ScriptedChat();
        c.turns.add(toolTurn("i1", "tool_invoke",
            "{\"tool\":\"run_backtest_like\",\"args\":{\"strategy\":\"value\"}}"));
        c.turns.add(reply("done"));
        var r = run(c);

        var result = lastToolMessage(c, 1);
        assertTrue(result.contains("[run_backtest_like] ran:run_backtest_like"),
            () -> "内层工具结果应回灌: " + result);
        assertTrue(r.toolsUsed().contains("run_backtest_like"), "执行账本记真实工具名");
        assertFalse(r.toolsUsed().contains("tool_invoke"), "管道工具不计入研究工具使用");
    }

    @Test
    void invokeRefusesToolsThatNeedApproval() throws Exception {
        var c = new ScriptedChat();
        c.turns.add(toolTurn("i2", "tool_invoke", "{\"tool\":\"dangerous_write\"}"));
        c.turns.add(reply("done"));
        var r = run(c);

        var result = lastToolMessage(c, 1);
        assertTrue(result.contains("需要审批或被拒绝"), () -> "写工具不得被绕过: " + result);
        assertFalse(EXECUTED.contains("dangerous_write"), "写工具根本没被执行");
        assertFalse(r.toolsUsed().contains("dangerous_write"));
    }

    @Test
    void invokeRefusesHeavyReadOnlyAndTradeLongTailTools() throws Exception {
        var c = new ScriptedChat();
        c.turns.add(toolTurn("h1", "tool_invoke", "{\"tool\":\"heavy_read\"}"));
        c.turns.add(toolTurn("t1", "tool_invoke", "{\"tool\":\"trade_like\"}"));
        c.turns.add(reply("done"));
        run(c);

        String heavy = lastToolMessage(c, 1);
        assertTrue(heavy.contains("需要审批或被拒绝"), heavy);
        assertFalse(EXECUTED.contains("heavy_read"), "重型工具不得经 tool_invoke 执行");
        String trade = lastToolMessage(c, 2);
        assertTrue(trade.contains("需要审批或被拒绝"), trade);
        assertFalse(EXECUTED.contains("trade_like"), "交易工具不得经 tool_invoke 执行");
    }

    @Test
    void deniedToolsStayHiddenFromLongTailDirectory() throws Exception {
        var deniedSpec = new AgentSpec("chat-like", "对话", List.of("core"),
            java.util.Set.of("run_backtest_like"), "", "");
        var c = new ScriptedChat();
        c.turns.add(toolTurn("d1", "tool_search", "{\"query\":\"回测\"}"));
        c.turns.add(reply("done"));
        var r = run(c, deniedSpec);

        var result = lastToolMessage(c, 1);
        assertFalse(result.contains("run_backtest_like"),
            () -> "deniedTools 不得经长尾目录复活: " + result);
        assertEquals(AgentRunner.StopReason.ANSWERED, r.reason());
    }

    @Test
    void directoryIsOptIn() throws Exception {
        var c = new ScriptedChat();
        c.turns.add(reply("done"));
        var chat = c;
        var registry = registry();
        var runner = new AgentRunner(chat, runtime(), registry,
            new ReviewGate((v, e, s) -> ReviewPolicy.Review.fp()), AgentRunner.RunBudget.of(4));
        // 默认 Options（不带 withToolDirectory）
        runner.run(SPEC, Ability.Bindings.of(Map.of()), "任务",
            new AgentRunner.Options("preamble", null));
        var names = c.turnCalls.get(0).tools().stream().map(ToolDef::name).toList();
        assertFalse(names.contains("tool_search"), "未开启时不挂目录入口");
        assertFalse(names.contains("tool_invoke"));
    }

    // ── 夹具 ────────────────────────────────────────────────

    private static final List<String> EXECUTED = new ArrayList<>();

    private static AbilityRegistry registry() {
        var core = new TestAbility("core", List.of(tool("visible_tool")));
        var longTail = new TestAbility("longtail", List.of(
            ToolDef.builder("run_backtest_like").description("运行回测（长尾）").readOnly()
                .executor(args -> { EXECUTED.add("run_backtest_like"); return "ran:run_backtest_like"; })
                .build(),
            ToolDef.builder("dangerous_write").description("写操作（需审批）")
                .executor(args -> { EXECUTED.add("dangerous_write"); return "ran:dangerous_write"; })
                .build(),
            ToolDef.builder("heavy_read").description("重型只读（长尾）").readOnly().heavy()
                .executor(args -> { EXECUTED.add("heavy_read"); return "ran:heavy_read"; })
                .build(),
            ToolDef.builder("trade_like").description("交易类（长尾）").trade()
                .executor(args -> { EXECUTED.add("trade_like"); return "ran:trade_like"; })
                .build()));
        return new AbilityRegistry(List.of(core, longTail));
    }

    private static AgentRunner.RunReport run(ScriptedChat chat) throws Exception {
        return run(chat, SPEC);
    }

    private static AgentRunner.RunReport run(ScriptedChat chat, AgentSpec spec) throws Exception {
        var runner = new AgentRunner(chat, runtime(), registry(),
            new ReviewGate((v, e, s) -> ReviewPolicy.Review.fp()), AgentRunner.RunBudget.of(4));
        return runner.run(spec, Ability.Bindings.of(Map.of()), "任务",
            new AgentRunner.Options("preamble", null, false, null, null, "chat")
                .withToolDirectory());
    }

    private static ToolRuntime runtime() {
        return new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
    }

    private static String lastToolMessage(ScriptedChat chat, int turnIndex) {
        var msgs = chat.turnCalls.get(turnIndex).messages();
        for (int i = msgs.size() - 1; i >= 0; i--) {
            if ("tool".equals(msgs.get(i).get("role")))
                return String.valueOf(msgs.get(i).get("content"));
        }
        return "";
    }

    private static ToolDef tool(String name) {
        return ToolDef.builder(name).description("d").readOnly()
            .executor(args -> "ran:" + name).build();
    }

    private record TestAbility(String id, List<ToolDef> defs) implements Ability {
        @Override public String title() { return id; }
        @Override public String whenToUse() { return "when " + id; }
        @Override public List<ToolDef> tools(Bindings run) { return defs; }
    }

    private record TurnCall(List<Map<String, Object>> messages, List<ToolDef> tools) {}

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

    private static TurnChat.TurnReply toolTurn(String id, String name, String argsJson) {
        return new TurnChat.TurnReply(null,
            List.of(new TurnChat.ToolCall(id, name, JsonUtils.parseObject(argsJson))), null);
    }
}
