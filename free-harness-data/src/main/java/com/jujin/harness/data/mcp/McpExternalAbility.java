package com.jujin.harness.data.mcp;

import com.jujin.harness.data.ability.Ability;
import com.jujin.harness.data.tools.ToolDef;
import java.util.List;

/**
 * MCP 外部工具能力 — 把 {@link McpToolsService} 发现的 mcp_* 工具以 Ability
 * 名义注册进能力池。工具随 mcp.json 配置动态变化（懒连接 + 后台预热），
 * 未配置 server 时工具面为空。
 */
public final class McpExternalAbility implements Ability {

    private final McpToolsService mcp;

    @com.jujin.freeway.ioc.annotation.Inject
    public McpExternalAbility(McpToolsService mcp) { this.mcp = mcp; }

    @Override public String id() { return "mcp-external"; }

    @Override public String title() { return "MCP 外部工具"; }

    @Override public String whenToUse() {
        return "外部系统经 MCP 协议接入的工具（名称以 mcp_ 开头）：仅当内置数据源"
            + "（行情/基本面/新闻/资金流）无法回答时使用。工具集随 ~/.free-harness/mcp.json 配置变化。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        if (mcp == null || !mcp.enabled()) return List.of();
        return mcp.tools();
    }
}
