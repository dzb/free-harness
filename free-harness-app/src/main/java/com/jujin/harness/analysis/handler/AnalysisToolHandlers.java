package com.jujin.harness.analysis.handler;
import com.jujin.harness.market.store.InvalidationTracker;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.market.mcp.McpToolsService;
import com.jujin.harness.market.web.WebToolsService;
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

    /** GET /api/invalidations?code=xxx — 判断验证账本（待复核 or 某股全部）。 */
    public static final class Invalidations implements RouteHandler {
        private final com.jujin.harness.market.store.InvalidationTracker tracker;
        public Invalidations(@Inject com.jujin.harness.market.store.InvalidationTracker tracker) {
            this.tracker = tracker;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = ctx.queryParam("code").orElse(null);
            var list = code != null && !code.isBlank()
                ? tracker.byCode(code.trim(), 20)
                : tracker.pending(30);
            ctx.sendJson(200, Map.of("count", list.size(), "tickets", list.stream().map(t -> {
                var m = new LinkedHashMap<String, Object>();
                m.put("id", t.id());
                m.put("code", t.code());
                m.put("name", t.name());
                m.put("investStyle", t.investStyle());
                m.put("decision", t.decision());
                m.put("confidence", t.confidence());
                m.put("invalidation", t.invalidation());
                m.put("conditionType", t.conditionType());
                if (t.priceLevel() != null) m.put("priceLevel", t.priceLevel().toPlainString());
                if (t.direction() != null) m.put("direction", t.direction());
                m.put("createdAt", t.createdAt());
                m.put("dueDate", t.dueDate());
                m.put("verdict", t.verdict());
                if (t.note() != null) m.put("note", t.note());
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

    /**
     * AI 自举配置（soloncode ManagerTalent 思路）：运行时新增/覆盖一个 MCP server，
     * 持久化到 mcp.json 并热重载。body = server 定义（name 必填；stdio 传
     * command/args/env，远程传 type=url）。MCP_SERVERS 内联模式返回 400。
     */
    public static final class McpAddServer implements RouteHandler {
        private final McpToolsService mcp;
        public McpAddServer(@Inject McpToolsService mcp) { this.mcp = mcp; }
        @Override public void handle(HttpContext ctx) throws Exception {
            JsonObject body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            if (body == null) { ctx.sendJson(400, Map.of("error", "JSON body required")); return; }
            try {
                var cfg = mcp.addServer(body.toMap());
                ctx.sendJson(200, Map.of("added", true, "server", cfg.toMap()));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (IllegalStateException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            }
        }
    }

    /** 移除一个 MCP server（持久化 + 热重载）。 */
    public static final class McpRemoveServer implements RouteHandler {
        private final McpToolsService mcp;
        public McpRemoveServer(@Inject McpToolsService mcp) { this.mcp = mcp; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String name = com.jujin.harness.market.DataUtils.pathVar(ctx, "name");
            try {
                boolean removed = mcp.removeServer(name);
                ctx.sendJson(removed ? 200 : 404, Map.of("removed", removed));
            } catch (IllegalStateException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            }
        }
    }
}
