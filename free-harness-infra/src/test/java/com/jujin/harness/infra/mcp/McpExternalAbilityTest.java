package com.jujin.harness.infra.mcp;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.approval.ApprovalScope;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.ToolAuditEvent;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.ReviewGate;
import com.jujin.harness.agent.runner.ReviewPolicy;
import com.jujin.harness.agent.runner.TurnChat;
import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.tool.ToolRuntime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** McpExternalAbility 四阶段降级 + 审批旋钮单测（服务层用桩注入，不连真 server）。 */
class McpExternalAbilityTest {

    /** 可注入任意工具列表的 ability（绕过服务层）。 */
    private static McpExternalAbility abilityWith(List<ToolDef> tools, String approval) {
        return new McpExternalAbility(new McpToolsService.Stub(tools), approval);
    }

    private static ToolDef mcpTool(String name) {
        return ToolDef.builder(name).description("desc of " + name + ".")
            .executor(args -> "ran:" + name).build();
    }

    private static List<ToolDef> nTools(int n) {
        var out = new ArrayList<ToolDef>();
        for (int i = 0; i < n; i++) out.add(mcpTool("mcp_s_tool_" + i));
        return out;
    }

    // ── 阶段 1：≤24 平铺 ────────────────────────────────────

    @Test
    void stage1FlatBelow24() {
        var a = abilityWith(nTools(24), "allow");
        var tools = a.tools(Ability.Bindings.NONE);
        assertEquals(24, tools.size());
        assertTrue(tools.get(0).inputSchema().contains("additionalProperties"),
            "阶段 1 保留完整 schema");
        assertFalse(tools.stream().anyMatch(t -> t.name().equals("mcp_tool_detail")));
    }

    // ── 阶段 2：25-100 桩 schema + detail 代理 ───────────────

    @Test
    void stage2TruncatedDescriptionKeepsFullSchema() {
        var a = abilityWith(nTools(25), "allow");
        var tools = a.tools(Ability.Bindings.NONE);
        assertEquals(25, tools.size(), "截断描述，不再有 detail 代理");
        var stub = tools.get(0);
        assertTrue(stub.inputSchema().contains("additionalProperties"), "阶段 2 保留完整 schema");
        assertTrue(stub.description().length() <= 121, "描述截断");
        assertFalse(tools.stream().anyMatch(t -> t.name().equals("mcp_tool_detail")));
    }

    // ── 阶段 3：>100 两代理 ─────────────────────────────────

    @Test
    void stage3ProxiesAbove100() throws Exception {
        var a = abilityWith(nTools(101), "allow");
        var tools = a.tools(Ability.Bindings.NONE);
        assertEquals(2, tools.size(), "只有 search + call");
        var names = tools.stream().map(ToolDef::name).toList();
        assertTrue(names.contains("mcp_search_tools"));
        assertTrue(names.contains("mcp_call_tool"));

        var search = tools.get(0).name().equals("mcp_search_tools") ? tools.get(0) : tools.get(1);
        var call = tools.get(0).name().equals("mcp_search_tools") ? tools.get(1) : tools.get(0);
        String hits = search.execute(JsonUtils.parseObject("{\"query\":\"tool_10\"}"));
        assertTrue(hits.contains("mcp_s_tool_10"));
        assertTrue(hits.contains("mcp_s_tool_100"));
        assertFalse(hits.contains("mcp_s_tool_11\n"), "只该命中含 tool_10 的名字");

        String ran = call.execute(JsonUtils.parseObject(
            "{\"tool\":\"mcp_s_tool_5\",\"args\":{}}"));
        assertEquals("ran:mcp_s_tool_5", ran);
        assertTrue(call.execute(JsonUtils.parseObject("{\"tool\":\"ghost\"}"))
            .startsWith("Unknown tool"));
    }

    // ── 审批旋钮 ────────────────────────────────────────────

    @Test
    void approvalAllowIsDefaultAndAskFailsClosed() {
        assertTrue(abilityWith(nTools(1), "allow").autoAllow("x", false),
            "缺省 allow：写工具也放行");
        assertFalse(abilityWith(nTools(1), "ask").autoAllow("x", false),
            "ask：写工具待审批");
        assertTrue(abilityWith(nTools(1), "ask").autoAllow("x", true),
            "ask：只读仍放行");
        assertTrue(abilityWith(nTools(1), "allow").autoAllowHeavy("x", false));
        assertFalse(abilityWith(nTools(1), "ask").autoAllowHeavy("x", false),
            "ask mode must not opt into heavy bypass");
    }


    // ── 阶段 3 代理的审批/守卫回归 ───────────────────────────

    private static ToolRuntime runtime() {
        return new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
    }

    private static ToolFace proxyFace(McpExternalAbility ability) {
        var tools = ability.tools(Ability.Bindings.NONE);
        var owners = new LinkedHashMap<String, Ability>();
        for (var t : tools) owners.put(t.name(), ability);
        return new ToolFace(AgentSpec.of("ag", "Agent", List.of()), tools, List.of(ability),
            Map.copyOf(owners));
    }

    private static List<ToolDef> countingTools(AtomicInteger ran) {
        var all = new ArrayList<>(nTools(101));
        all.set(0, ToolDef.builder("mcp_s_tool_0").description("target").executor(args -> {
            ran.incrementAndGet();
            return "ran:inner";
        }).build());
        return all;
    }

    private static final String CALL_0 = "{\"tool\":\"mcp_s_tool_0\",\"args\":{}}";

    @Test
    void proxyInAllowModeDispatchesInnerThroughRuntimeAndAudits() {
        var ran = new AtomicInteger();
        var rt = runtime();
        var ability = new McpExternalAbility(new McpToolsService.Stub(countingTools(ran)),
            "allow", rt);
        var events = new ArrayList<ToolAuditEvent>();
        rt.setAuditSink(events::add);
        String text = rt.dispatch(proxyFace(ability), "mcp_call_tool",
            JsonUtils.parseObject(CALL_0));
        assertEquals("ran:inner", text);
        assertEquals(1, ran.get());
        assertTrue(events.stream().anyMatch(e -> "mcp_s_tool_0".equals(e.tool())),
            "inner tool must enter ToolRuntime audit, not only the proxy call");
    }

    @Test
    void proxyInAskModeAsksAndDoesNotExecuteInAutoMode() {
        var ran = new AtomicInteger();
        var rt = runtime();
        var ability = new McpExternalAbility(new McpToolsService.Stub(countingTools(ran)),
            "ask", rt);
        var face = proxyFace(ability);
        var args = JsonUtils.parseObject(CALL_0);
        String text = rt.dispatch(face, "mcp_call_tool", args);
        assertTrue(text.contains("待人工审批"), text);
        assertEquals(0, ran.get());

        var auto = rt.dispatchWithVerdict(face, "mcp_call_tool", args, false,
            new ApprovalScope(ApprovalMode.AUTO));
        assertTrue(auto.output().contains("待人工审批"), auto.output());
        assertEquals(0, ran.get(), "AUTO must not bypass the MCP proxy approval");
    }

    @Test
    void explicitlyApprovedProxyCoversHeavyInnerTool() {
        var ran = new AtomicInteger();
        var rt = runtime();
        var ability = new McpExternalAbility(new McpToolsService.Stub(countingTools(ran)),
            "ask", rt);
        var events = new ArrayList<ToolAuditEvent>();
        rt.setAuditSink(events::add);
        String text = rt.dispatch(proxyFace(ability), "mcp_call_tool",
            JsonUtils.parseObject(CALL_0), false, PermissionEngine.Decision.ALLOW);
        assertEquals("ran:inner", text);
        assertEquals(1, ran.get());
        assertTrue(events.stream().anyMatch(e -> "mcp_s_tool_0".equals(e.tool())));
    }

    @Test
    void approvedOuterDoesNotCoverInnerAlwaysAsk() {
        var ran = new AtomicInteger();
        var all = new ArrayList<>(nTools(101));
        all.set(0, ToolDef.builder("mcp_s_tool_0").description("target").alwaysAsk()
            .executor(args -> { ran.incrementAndGet(); return "ran:inner"; }).build());
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var ability = new McpExternalAbility(new McpToolsService.Stub(all), "ask", rt);
        var scope = new ApprovalScope(ApprovalMode.ASK);
        var reply = rt.dispatchWithVerdict(proxyFace(ability), "mcp_call_tool",
            JsonUtils.parseObject(CALL_0), false, PermissionEngine.Decision.ALLOW, scope);
        assertTrue(reply.output().contains("待人工审批"), reply.output());
        assertEquals(0, ran.get(),
            "an approved proxy must not silently bypass an inner alwaysAsk gate");
    }

    @Test
    void nonSuspendNestedAskKeepsOldTextFallbackWithoutExecuting() {
        var ran = new AtomicInteger();
        var rules = List.of(PermissionEngine.Rule.of("ask-inner", "mcp_s_tool_0",
            PermissionEngine.Decision.ASK, 10, "confirm inner"));
        var rt = new ToolRuntime(new PermissionEngine(rules, PermissionEngine.Decision.ALLOW));
        var ability = new McpExternalAbility(new McpToolsService.Stub(countingTools(ran)),
            "ask", rt);
        var scope = new ApprovalScope(ApprovalMode.ASK);
        var reply = rt.dispatchWithVerdict(proxyFace(ability), "mcp_call_tool",
            JsonUtils.parseObject(CALL_0), false, PermissionEngine.Decision.ALLOW, scope);
        assertTrue(reply.output().contains("待人工审批"), reply.output());
        assertEquals(0, ran.get(),
            "non-suspend callers must keep the text fallback, not get an unchecked exception");
    }

    @Test
    void perToolDenyStillBlocksProxiedCall() {
        var ran = new AtomicInteger();
        var rules = List.of(PermissionEngine.Rule.of("deny-inner", "mcp_s_tool_0",
            PermissionEngine.Decision.DENY, 10, "deny"));
        var rt = new ToolRuntime(new PermissionEngine(rules, PermissionEngine.Decision.ALLOW));
        var ability = new McpExternalAbility(new McpToolsService.Stub(countingTools(ran)),
            "ask", rt);
        String text = rt.dispatch(proxyFace(ability), "mcp_call_tool",
            JsonUtils.parseObject(CALL_0), false, PermissionEngine.Decision.ALLOW);
        assertTrue(text.contains("工具调用被拒绝"), text);
        assertEquals(0, ran.get(), "permissions.json DENY by actual tool name must apply");
    }


    /** Scripted TurnChat for end-to-end MCP nested-approval tests. */
    private static final class ScriptedChat implements TurnChat {
        private final Deque<TurnReply> turns = new ArrayDeque<>();
        ScriptedChat add(TurnReply reply) { turns.add(reply); return this; }
        @Override public TurnReply turn(List<Map<String, Object>> messages, List<ToolDef> tools) {
            return turns.removeFirst();
        }
        @Override public JsonObject structured(String systemPrompt, String userMessage) {
            return JsonUtils.parseObject("{\"met\":false}");
        }
    }

    @Test
    void hundredPlusMcpToolsNestedAskThroughRealAbilitySuspendsTwiceAndResumes()
            throws Exception {
        var seenArgs = new AtomicReference<String>();
        var ran = new AtomicInteger();
        var all = new ArrayList<ToolDef>(nTools(101));
        all.set(0, ToolDef.builder("mcp_s_tool_0").description("sensitive MCP tool")
            .executor(args -> {
                ran.incrementAndGet();
                seenArgs.set(String.valueOf(args.get("q")));
                return "ran:mcp_s_tool_0";
            }).build());

        var runtime = new ToolRuntime(new PermissionEngine(List.of(
            PermissionEngine.Rule.of("ask-inner", "mcp_s_tool_0",
                PermissionEngine.Decision.ASK, 10, "confirm inner")),
            PermissionEngine.Decision.ALLOW));
        var ability = new McpExternalAbility(new McpToolsService.Stub(all), "ask", runtime);
        var spec = AgentSpec.of("mcp-agent", "MCP Agent", List.of(ability.id()),
            "run MCP tools", "use MCP tools");
        var registry = new AbilityRegistry(List.of(ability));
        var chat = new ScriptedChat();
        chat.add(new TurnChat.TurnReply(null, List.of(new TurnChat.ToolCall("c1",
            "mcp_call_tool", JsonUtils.parseObject(
                "{\"tool\":\"mcp_s_tool_0\",\"args\":{\"q\":\"orig\"}}"))), null));

        var runner = new AgentRunner(chat, runtime, registry,
            new ReviewGate((v, e, st) -> ReviewPolicy.Review.fp()), AgentRunner.RunBudget.of(4));
        var opts = new AgentRunner.Options("preamble", null, true);

        // >100 MCP tools are exposed as the two proxies; the inner tool is not exposed flat.
        assertEquals(2, registry.resolve(spec, Ability.Bindings.NONE).tools().size());
        var outer = assertThrows(AgentRunner.Suspended.class,
            () -> runner.run(spec, Ability.Bindings.NONE, "任务", opts));
        assertEquals("mcp_call_tool", outer.toolName);
        assertEquals(0, ran.get(), "outer suspension must not execute the MCP tool");

        var outerDecision = ApprovalDecision.approve(true).comment("outer note")
            .modifiedArgs(Map.of("args", Map.of("q", "edited")));
        var nested = assertThrows(AgentRunner.Suspended.class,
            () -> runner.resume(spec, Ability.Bindings.NONE, opts, outer,
                Map.of("c1", outerDecision)));
        assertEquals(1, nested.pendingApprovals.size());
        var card = nested.pendingApprovals.get(0);
        assertEquals("mcp_s_tool_0", card.toolName());
        assertTrue(card.callId().startsWith("c1#nested"), card.callId());
        assertTrue(card.argsJson().contains("edited"), "outer modified args reach nested MCP call");
        assertEquals(0, ran.get(), "explicit inner ASK must not execute before its own approval");

        chat.add(new TurnChat.TurnReply("MCP 调用完成", List.of(), null));
        var report = runner.resume(spec, Ability.Bindings.NONE, opts, nested,
            Map.of(card.callId(), ApprovalDecision.approve()));
        assertEquals(AgentRunner.StopReason.ANSWERED, report.reason());
        assertEquals(1, ran.get(), "approved nested MCP tool executes exactly once");
        assertEquals("edited", seenArgs.get());
        assertTrue(report.toolsUsed().contains("mcp_call_tool"),
            "the outer proxy call must remain visible in the tool trace");
    }

}
