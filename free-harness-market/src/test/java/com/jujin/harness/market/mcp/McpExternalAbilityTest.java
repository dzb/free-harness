package com.jujin.harness.market.mcp;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.ArrayList;
import java.util.List;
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
    void stage2StubSchemasWithDetailProxy() throws Exception {
        var a = abilityWith(nTools(25), "allow");
        var tools = a.tools(Ability.Bindings.NONE);
        assertEquals(26, tools.size(), "25 桩 + 1 detail");
        var stub = tools.get(0);
        assertEquals("{\"type\":\"object\"}", stub.inputSchema(), "阶段 2 桩 schema");
        assertTrue(stub.description().length() <= 121, "描述截断");

        var detail = tools.stream().filter(t -> t.name().equals("mcp_tool_detail"))
            .findFirst().orElseThrow();
        String full = detail.execute(JsonUtils.parseObject("{\"tool\":\"mcp_s_tool_7\"}"));
        assertTrue(full.contains("mcp_s_tool_7"));
        assertTrue(full.contains("additionalProperties"), "detail 返回完整 schema");
        assertTrue(detail.execute(JsonUtils.parseObject("{\"tool\":\"nope\"}"))
            .startsWith("Unknown tool"));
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
    }
}
