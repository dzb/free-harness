package com.jujin.harness.app.ops.handler;
import com.jujin.harness.market.store.InvalidationLedger;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.infra.mcp.McpToolsService;
import com.jujin.harness.infra.web.WebToolsService;
import com.jujin.freeway.http.HttpExchange;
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
public final class ToolHandlers {

    private ToolHandlers() {}

    public static final class ListTools implements RouteHandler {
        private final AbilityRegistry abilities;
        private final WebToolsService web;
        private final McpToolsService mcp;
        public ListTools(@Inject AbilityRegistry abilities, @Inject WebToolsService web,
                         @Inject McpToolsService mcp) {
            this.abilities = abilities; this.web = web; this.mcp = mcp;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var groups = new ArrayList<Map<String, Object>>();
            for (Ability a : abilities.all()) {
                var tools = new ArrayList<Map<String, Object>>();
                for (var t : a.tools(Ability.Bindings.NONE)) {
                    var tm = new java.util.LinkedHashMap<String, Object>();
                    // 保留旧 JSON 字段的实际序列化顺序（历史 Map.of 迭代顺序）；
                    // 新治理字段只追加在尾部。
                    tm.put("alwaysAsk", t.alwaysAsk());
                    tm.put("description", t.description());
                    tm.put("name", t.name());
                    tm.put("readOnly", t.readOnly());
                    // 治理元数据（D2a）：保留旧字段/顺序，新字段追加在后。
                    tm.put("resourceClass",
                        t.resourceClass().name().toLowerCase(java.util.Locale.ROOT));
                    tm.put("sideEffect",
                        t.sideEffect().name().toLowerCase(java.util.Locale.ROOT));
                    tm.put("maxConcurrent", t.maxConcurrent());
                    tm.put("maxOutputChars", t.maxOutputChars());
                    tools.add(tm);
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

    /**
     * POST /api/tools/invoke — 前端按钮 = agent 工具的 UI 投影（前端 agent 化 F1/U1）。
     * body: {tool, args}。语义（审计纠偏）：走正常 dispatch——非 autoAllow 写工具在
     * owner 审批层返回"待人工审批"文本（fail-closed，前端渲染非成功态）；
     * PermissionEngine 的用户 DENY 规则仍先查——管理员可禁某工具的 UI 触发。
     * 返回 {tool, result, parsedJson?, elapsedMs}——result 为工具文本；合法 JSON 对象
     * 同时给 parsedJson（前端图表/表格消费），解析失败降级原文不 500。
     */
    public static final class Invoke implements RouteHandler {
        private final AbilityRegistry abilities;
        private final com.jujin.harness.agent.tool.ToolRuntime toolRuntime;
        private final com.jujin.harness.agent.tool.PermissionEngine userRules;
        private final com.jujin.harness.app.ops.AdminAuth auth;
        public Invoke(@Inject AbilityRegistry abilities,
                      @Inject com.jujin.harness.agent.tool.ToolRuntime toolRuntime,
                      @Inject com.jujin.harness.agent.tool.PermissionEngine userRules,
                      @Inject com.jujin.harness.app.ops.AdminAuth auth) {
            this.abilities = abilities;
            this.toolRuntime = toolRuntime;
            this.userRules = userRules;
            this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.require(ctx)) return;
            toolRuntime.resetRun();   // keep-alive 连接单线程——守卫/aborted 状态不得跨请求累积（审计 P1-5）
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            String tool = body != null ? body.getString("tool") : null;
            if (tool == null || tool.isBlank()) { ctx.sendJson(400, Map.of("error", "tool required")); return; }
            var args = body.get("args") instanceof JsonObject o ? o : null;

            // 全能力组一次 resolve，face.ownerOf 找属主（工具名先注册者胜语义与 dispatch 一致）
            var allIds = abilities.all().stream().map(a -> a.id()).toList();
            var face = abilities.resolve(
                com.jujin.harness.agent.ability.AgentSpec.of("ui-operator", "UI 操作", allIds),
                com.jujin.harness.agent.ability.Ability.Bindings.NONE);
            var ownerFace = face.ownerOf(tool);
            if (ownerFace == null) { ctx.sendJson(404, Map.of("error", "未知工具: " + tool)); return; }
            var owner = ownerFace;

            // 用户 DENY 规则优先于点击授权（管理员禁用语义）
            var decision = userRules.evaluate(tool,
                args != null ? args.toMap() : Map.of(), new StringBuilder());
            if (decision.decision() == com.jujin.harness.agent.tool.PermissionEngine.Decision.DENY) {
                ctx.sendJson(403, Map.of("error", "工具被禁用", "rule", decision.ruleName()));
                return;
            }

            long t0 = System.currentTimeMillis();
            try {
                var dr = toolRuntime.dispatchWithVerdict(face, tool, args, false);
                String result = dr.output();
                // parsedJson 双通道——解析失败降级原文（不 500，审计 P2-10）
                Object parsed = null;
                if (result != null && result.strip().startsWith("{")) {
                    try { parsed = com.jujin.freeway.commons.json.JsonUtils.parseObject(result.strip()); }
                    catch (Exception ignored) { }
                }
                var reply = dr.reply();
                ctx.sendJson(200, Map.of("tool", tool, "ability", owner.id(),
                    "result", result != null ? result : "",
                    "ok", reply != null && reply.ok(),
                    "degraded", reply != null && reply.degraded(),
                    "meta", reply != null ? reply.meta() : Map.of(),
                    "elapsedMs", System.currentTimeMillis() - t0,
                    "parsedJson", parsed != null ? parsed : Map.of()));
            } catch (com.jujin.harness.agent.tool.ToolRuntime.AbortedException e) {
                ctx.sendJson(409, Map.of("tool", tool, "error", "守卫中止: " + e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("tool", tool, "error", String.valueOf(e.getMessage())));
            }
        }
    }

    public static final class McpStatus implements RouteHandler {
        private final McpToolsService mcp;
        public McpStatus(@Inject McpToolsService mcp) { this.mcp = mcp; }
        @Override public void handle(HttpExchange ctx) throws Exception {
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
        private final com.jujin.harness.market.store.InvalidationLedger tracker;
        public Invalidations(@Inject com.jujin.harness.market.store.InvalidationLedger tracker) {
            this.tracker = tracker;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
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
        private final com.jujin.harness.app.ops.AdminAuth admin;
        public McpReload(@Inject McpToolsService mcp,
                         @Inject com.jujin.harness.app.ops.AdminAuth admin) {
            this.mcp = mcp;
            this.admin = admin;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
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
        private final com.jujin.harness.app.ops.AdminAuth admin;
        public McpAddServer(@Inject McpToolsService mcp,
                            @Inject com.jujin.harness.app.ops.AdminAuth admin) {
            this.mcp = mcp;
            this.admin = admin;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            JsonObject body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            if (body == null) { ctx.sendJson(400, Map.of("error", "JSON body required")); return; }
            try {
                var cfg = mcp.addServer(body.toMap());
                // 响应只返回白名单，绝不回传 headers/env/args/command（凭据/命令注入面）
                var safe = new java.util.LinkedHashMap<String, Object>();
                safe.put("name", cfg.name());
                safe.put("type", cfg.transport() == null ? ""
                    : cfg.transport().name().toLowerCase(java.util.Locale.ROOT));
                safe.put("url", cfg.url() == null ? "" :
                    com.jujin.harness.kernel.SecretRedactor.urlForLog(cfg.url()));
                safe.put("enabled", cfg.enabled());
                var resp = new java.util.LinkedHashMap<String, Object>();
                resp.put("added", true);
                resp.put("name", cfg.name());
                resp.put("server", safe);
                ctx.sendJson(200, resp);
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
        private final com.jujin.harness.app.ops.AdminAuth admin;
        public McpRemoveServer(@Inject McpToolsService mcp,
                               @Inject com.jujin.harness.app.ops.AdminAuth admin) {
            this.mcp = mcp;
            this.admin = admin;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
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
