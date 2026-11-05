package com.jujin.harness.analysis.handler;

import com.jujin.harness.data.ability.Ability;
import com.jujin.harness.data.ability.AbilityRegistry;
import com.jujin.harness.data.mcp.McpToolsService;
import com.jujin.harness.data.web.WebToolsService;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具面观测路由 — 诊断 agent 实际能看到的工具（按能力分组），以及 MCP server
 * 的连接状态。配置坏掉时这里是第一现场。
 */
public final class AnalysisToolHandlers {

    private AnalysisToolHandlers() {}

    public static final class ListTools implements RouteHandler {
        private final AbilityRegistry abilities;
        private final WebToolsService web;
        private final McpToolsService mcp;
        public ListTools(@Inject AbilityRegistry abilities, @Inject WebToolsService web,
                         @Inject McpToolsService mcp) {
            this.abilities = abilities; this.web = web; this.mcp = mcp;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var groups = new ArrayList<Map<String, Object>>();
            for (Ability a : abilities.all()) {
                var tools = new ArrayList<Map<String, Object>>();
                for (var t : a.tools(Ability.Bindings.NONE)) {
                    tools.add(Map.of("name", t.name(), "description", t.description(),
                        "readOnly", t.readOnly()));
                }
                var g = new LinkedHashMap<String, Object>();
                g.put("abilityId", a.id());
                g.put("title", a.title());
                g.put("whenToUse", a.whenToUse());
                g.put("tools", tools);
                groups.add(g);
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("abilities", groups);
            m.put("webEnabled", web.enabled());
            m.put("mcpEnabled", mcp.enabled());
            ctx.sendJson(200, m);
        }
    }

    public static final class McpStatus implements RouteHandler {
        private final McpToolsService mcp;
        public McpStatus(@Inject McpToolsService mcp) { this.mcp = mcp; }
        @Override public void handle(HttpContext ctx) throws Exception {
            List<McpToolsService.ServerStatus> ss = mcp.status();
            ctx.sendJson(200, Map.of(
                "enabled", mcp.enabled(),
                "servers", ss.stream().map(s -> {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("name", s.name());
                    m.put("enabled", s.enabled());
                    m.put("connected", s.connected());
                    m.put("toolCount", s.toolCount());
                    return m;
                }).toList()));
        }
    }

    /** 改完 mcp.json 后热重载（重连所有 server、重发现工具）。 */
    public static final class McpReload implements RouteHandler {
        private final McpToolsService mcp;
        public McpReload(@Inject McpToolsService mcp) { this.mcp = mcp; }
        @Override public void handle(HttpContext ctx) throws Exception {
            mcp.reload();
            ctx.sendJson(202, Map.of("reloading", true));
        }
    }
}
