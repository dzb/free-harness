package com.jujin.harness.analysis.handler;

import com.jujin.harness.data.mcp.McpToolsService;
import com.jujin.harness.data.web.WebToolsService;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具面观测路由 — 诊断 agent 实际能看到的工具（内置 web + MCP），
 * 以及 MCP server 的连接状态。配置坏掉时这里是第一现场。
 */
public final class AnalysisToolHandlers {

    private AnalysisToolHandlers() {}

    public static final class ListTools implements RouteHandler {
        private final WebToolsService web;
        private final McpToolsService mcp;
        public ListTools(@Inject WebToolsService web, @Inject McpToolsService mcp) {
            this.web = web; this.mcp = mcp;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var tools = new java.util.ArrayList<Map<String, Object>>();
            for (var t : web.tools()) {
                tools.add(Map.of("name", t.name(), "description", t.description(),
                    "source", "builtin-web", "readOnly", true));
            }
            for (var t : mcp.tools()) {
                tools.add(Map.of("name", t.name(), "description", t.description(),
                    "source", "mcp", "readOnly", t.readOnly()));
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("tools", tools);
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
