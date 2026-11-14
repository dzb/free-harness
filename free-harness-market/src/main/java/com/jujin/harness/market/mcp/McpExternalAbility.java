package com.jujin.harness.market.mcp;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 外部工具能力 — 把 {@link McpToolsService} 发现的 mcp_* 工具以 Ability
 * 名义注册进能力池，并实现 solon-ai McpGatewayTalent 的**四阶段降级**
 * （工具定义进每轮请求的 token，server 多时不截断而是降级）：
 *
 * <ol>
 *   <li>≤{@link #THRESHOLD_SUMMARY}：全量平铺（完整 schema）</li>
 *   <li>≤{@link #THRESHOLD_PROXY}：桩 schema（省 token）+ {@code mcp_tool_detail}
 *       取回单个工具的完整定义</li>
 *   <li>&gt;{@link #THRESHOLD_PROXY}：{@code mcp_search_tools} + {@code mcp_call_tool}
 *       两代理工具（渐进披露，工具再多不撑爆工具列表）</li>
 * </ol>
 *
 * <p>审批：{@code MCP_APPROVAL}（缺省 ask —— cindy fail-closed：外部 MCP 写工具
 * 全部待审批；chat HITL 审批卡与 /api/chat/hitl/respond 已就绪。显式设 allow 回旧语义）。
 */
public final class McpExternalAbility implements Ability {

    /** 阶段 1/2 分界：超过则桩 schema。 */
    static final int THRESHOLD_SUMMARY = 24;
    /** 阶段 2/3 分界：超过则只暴露两代理工具。 */
    static final int THRESHOLD_PROXY = 100;
    private static final int DESC_TRUNCATE = 120;

    private final McpToolsService mcp;
    private final boolean autoAllowWrites;

    @com.jujin.freeway.ioc.annotation.Inject
    public McpExternalAbility(
        McpToolsService mcp,
        @com.jujin.freeway.ioc.annotation.Symbol("${MCP_APPROVAL:ask}") String approval
    ) {
        this.mcp = mcp;
        this.autoAllowWrites = approval == null || !"ask".equalsIgnoreCase(approval.strip());
    }

    @Override public String id() { return "mcp-external"; }

    @Override public String title() { return "MCP 外部工具"; }

    @Override public String whenToUse() {
        return "外部系统经 MCP 协议接入的工具（名称以 mcp_ 开头）：仅当内置数据源"
            + "（行情/基本面/新闻/资金流）无法回答时使用。工具集随 ~/.free-harness/mcp.json 配置变化。";
    }

    /** MCP_APPROVAL=allow（缺省）全放行；ask = 全部待审批（cindy fail-closed）。 */
    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        return autoAllowWrites || readOnly;
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        if (mcp == null || !mcp.enabled()) return List.of();
        List<ToolDef> all = mcp.tools();
        if (all.size() <= THRESHOLD_SUMMARY) return all;
        if (all.size() <= THRESHOLD_PROXY) return summaryStage(all);
        return proxyStage(all);
    }

    /** 阶段 2：桩 schema + 截断描述 + mcp_tool_detail。执行器仍是真工具。 */
    private List<ToolDef> summaryStage(List<ToolDef> all) {
        var out = new ArrayList<ToolDef>();
        var detail = new LinkedHashMap<String, String>();
        for (ToolDef t : all) {
            detail.put(t.name(), t.description() + "\n" + t.inputSchema());
            out.add(t.degraded(truncate(t.description()), "{\"type\":\"object\"}"));
        }
        out.add(ToolDef.builder("mcp_tool_detail")
            .description("返回一个 MCP 工具的完整参数 schema。调用任何 mcp_* 工具前先取回它的参数定义。")
            .param("tool", "工具名，如 mcp_fs_read_file")
            .readOnly()
            .timeoutMs(5_000)
            .executor(args -> {
                String name = args != null ? args.getString("tool") : null;
                String d = name != null ? detail.get(name) : null;
                return d != null ? d : "Unknown tool: " + name + "。可用: " + detail.keySet();
            })
            .build());
        return List.copyOf(out);
    }

    /** 阶段 3：只暴露 search + call 两代理（渐进披露）。 */
    private List<ToolDef> proxyStage(List<ToolDef> all) {
        var byName = new LinkedHashMap<String, ToolDef>();
        for (ToolDef t : all) byName.put(t.name(), t);
        var real = Map.copyOf(byName);

        ToolDef search = ToolDef.builder("mcp_search_tools")
            .description("MCP 工具太多未平铺 — 按关键词搜索可用工具，返回名称与说明。"
                + "找到后用 mcp_call_tool 执行。")
            .param("query", "关键词（匹配工具名或描述）")
            .readOnly()
            .timeoutMs(5_000)
            .executor(args -> {
                String q = args != null && args.getString("query") != null
                    ? args.getString("query").toLowerCase() : "";
                var sb = new StringBuilder();
                int n = 0;
                for (ToolDef t : all) {
                    if (!q.isEmpty() && !(t.name().contains(q)
                            || t.description().toLowerCase().contains(q))) continue;
                    sb.append("- ").append(t.name()).append(": ").append(truncate(t.description())).append('\n');
                    if (++n >= 10) break;
                }
                return sb.isEmpty() ? "无匹配工具（共 " + all.size() + " 个）" : sb.toString();
            })
            .build();

        ToolDef call = ToolDef.builder("mcp_call_tool")
            .description("执行一个 MCP 工具。先用 mcp_search_tools 找到名称，"
                + "再把参数以 JSON 对象传入 args。")
            .param("tool", "工具名")
            .param("args", "object", false, "工具参数（JSON 对象，结构与 mcp_tool_detail/服务端定义一致）")
            .timeoutMs(60_000)
            .executor(args -> {
                String name = args != null ? args.getString("tool") : null;
                ToolDef target = name != null ? real.get(name) : null;
                if (target == null) return "Unknown tool: " + name + "（先用 mcp_search_tools 查询）";
                JsonObject inner = args != null && args.get("args") instanceof JsonObject o ? o : null;
                return target.execute(inner);
            })
            .build();

        return List.of(search, call);
    }

    private static String truncate(String d) {
        if (d == null) return "";
        return d.length() <= DESC_TRUNCATE ? d : d.substring(0, DESC_TRUNCATE) + "…";
    }
}
