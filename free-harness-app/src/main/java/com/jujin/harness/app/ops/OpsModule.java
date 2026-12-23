package com.jujin.harness.app.ops;

import com.jujin.harness.app.ops.handler.MemoryHandlers;
import com.jujin.harness.app.ops.handler.SearchHandlers;
import com.jujin.harness.app.ops.handler.AnalyticsHandlers;
import com.jujin.harness.app.ops.handler.OpsHandlers;
import com.jujin.harness.app.ops.handler.SystemHandlers;
import com.jujin.harness.app.ops.handler.ToolHandlers;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.harness.app.RuntimeInfoService;

/**
 * 运维与观测面 — 从 {@link DiagnosisModule} 拆出的独立装配单元（2026-11-08 基石版）。
 *
 * <p>职责：agent 工具面观测（能力池 / MCP servers）、记忆读删、验证账本、
 * 全文检索（诊断历史 FTS）、系统统计与健康聚合、data-pack 导出导入。
 *
 * <p>这些都是"运维/观测"关注点：不参与诊断编排，也不参与回测计算。集中在一处
 * 让 {@code DiagnosisModule} 专注诊断。
 *
 * <p>注：{@code POST /api/memory/{code}/reflect} 需要 {@link DiagnosisGraph}，
 * 该路由依赖诊断模块的绑定（两模块同装时容器解析）。
 */
public final class OpsModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        // 运维观测/画像/批量报价（get_system_status/audit_price_factors/get_profile/batch_quotes）
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(OpsAbility.class);
        // A16：管理端点鉴权（HARNESS_ADMIN_TOKEN；只对非 loopback 来源生效）
        b.bind(AdminAuth.class).to(AdminAuth.class);
        // 分析层导出触发/状态（DuckDB Parquet 分析层运维闭环；脚本由 Python + duckdb 执行）
        b.bind(AnalyticsExportService.class).to(AnalyticsExportService.class);
        // D2c-2：工具审计 JSONL（audit/tools.jsonl）+ 查询 API
        b.bind(com.jujin.harness.app.audit.ToolAudit.class)
            .to(com.jujin.harness.app.audit.ToolAudit.class);

        // DataPack 导入要在维护窗口内关池（A1，两级）——回调异常直接上抛中止导入：
        // 可恢复池（AppDatabases/账号库）关失败时文件未动，中止安全；
        // 主库（freeway Database）不可逆（close 后 borrow 永久失败），最后关，
        // 关成功即承诺"换库 + 导入后重启"，此后 market.db 访问 fail-fast。
        b.bind(DataPackService.class).to(c -> {
            var svc = new DataPackService();
            svc.setRecoverableCloser(() -> {
                c.get(com.jujin.harness.market.store.db.AppDatabases.class).close();
                c.get(com.jujin.harness.market.store.AccountStore.class).closeAccountDbs();
            });
            svc.setMarketCloser(() ->
                c.get(com.jujin.freeway.db.Database.class).close());
            return svc;
        });

        // freeway 2.0.0 agentic API：运行时描述交付（元数据快照——无服务实例无配置值）
        b.bind(RuntimeInfoService.class).to(RuntimeInfoService.class);
        // 工具审计接线：ToolRuntime 未装配时不得崩。
        b.contribute(RuntimeHook.class).add("ops.tool.audit", new RuntimeHook() {
            @Override public void start(Container c) {
                try {
                    c.get(com.jujin.harness.agent.tool.ToolRuntime.class)
                        .setAuditSink(c.get(com.jujin.harness.app.audit.ToolAudit.class));
                } catch (RuntimeException e) {
                    org.slf4j.LoggerFactory.getLogger(OpsModule.class)
                        .warn("工具审计未接线（ToolRuntime 不可用）: {}", e.getMessage());
                }
            }
            @Override public void stop(Container c) { }
        });
        b.contribute(RuntimeHook.class).add("ops.runtime.info", new RuntimeHook() {
            @Override public void start(Container c) {
                c.get(RuntimeInfoService.class).attach(c);
            }
            @Override public void stop(Container c) { }
        });
        // 分析层按需预热：重计算入口经 AnalyticsWarmup 回调到本服务；不做定时任务。
        b.contribute(RuntimeHook.class).add("ops.analytics.warmup", new RuntimeHook() {
            private volatile java.util.function.Consumer<String> listener;
            @Override public void start(Container c) {
                try {
                    try {
                        com.jujin.harness.market.analytics.AnalyticsSourceRevision
                            .ensure(c.get(com.jujin.freeway.db.Database.class));
                    } catch (RuntimeException e) {
                        org.slf4j.LoggerFactory.getLogger(OpsModule.class)
                            .warn("分析层源修订触发器安装失败: {}", e.getMessage());
                    }
                    var svc = c.get(AnalyticsExportService.class);
                    listener = reason -> svc.ensureAnalyticsReady(reason);
                    com.jujin.harness.market.analytics.AnalyticsWarmup.register(listener);
                } catch (RuntimeException e) {
                    org.slf4j.LoggerFactory.getLogger(OpsModule.class)
                        .warn("分析层按需预热未接线: {}", e.getMessage());
                }
            }
            @Override public void stop(Container c) {
                com.jujin.harness.market.analytics.AnalyticsWarmup.unregister(listener);
            }
        });

        var infoRoutes = b.contribute(Route.class);
        infoRoutes.add(Route.get("/api/runtime/description", Description.class));
        infoRoutes.add(Route.get("/api/runtime/build-info", BuildInfoRoute.class));
        infoRoutes.add(Route.get("/api/routes", Routes.class));
        infoRoutes.add(Route.get("/api/roles", Roles.class));

        var routes = b.contribute(Route.class);

        // ── agent 工具面观测 / MCP 管理 ─────────────────────────
        // 数据源健康台账（admin 读端点；数据在 market.health.SourceHealth 静态注册表）
        routes.add(Route.get("/api/data/sources", OpsHandlers.SourceHealthStatus.class));
        routes.add(Route.get("/api/tools", ToolHandlers.ListTools.class));
        routes.add(Route.get("/api/audit/tools",
            com.jujin.harness.app.ops.handler.ToolAuditHandlers.QueryTools.class));
        routes.add(Route.post("/api/tools/invoke", ToolHandlers.Invoke.class));
        routes.add(Route.get("/api/tools/mcp/status", ToolHandlers.McpStatus.class));
        routes.add(Route.post("/api/tools/mcp/reload", ToolHandlers.McpReload.class));
        routes.add(Route.post("/api/tools/mcp/servers", ToolHandlers.McpAddServer.class));
        routes.add(Route.delete("/api/tools/mcp/servers/{name}", ToolHandlers.McpRemoveServer.class));
        // 验证账本（诊断结论的失效条件）
        routes.add(Route.get("/api/invalidations", ToolHandlers.Invalidations.class));

        // ── 记忆（读/删/反思）──────────────────────────────────
        routes.add(Route.get("/api/memory", MemoryHandlers.MemoryList.class));
        routes.add(Route.get("/api/memory/stats", MemoryHandlers.MemoryStoreStats.class));
        routes.add(Route.get("/api/memory/calibration", MemoryHandlers.MemoryCalibration.class));
        routes.add(Route.get("/api/memory/{code}", MemoryHandlers.MemoryGet.class));
        routes.add(Route.delete("/api/memory/{code}", MemoryHandlers.MemoryDelete.class));
        routes.add(Route.post("/api/memory/{code}/reflect", MemoryHandlers.MemoryReflect.class));

        // ── 检索（通用 + 诊断历史 FTS）────────────────────────
        routes.add(Route.get("/api/search", SearchHandlers.Search.class));
        routes.add(Route.get("/api/diagnosis/search", SearchHandlers.DiagnosisSearch.class));

        // ── 系统统计 / 健康 ───────────────────────────────────
        routes.add(Route.get("/api/analysis/stats", SystemHandlers.Stats.class));
        routes.add(Route.get("/api/health/all", SystemHandlers.FullHealth.class));
        routes.add(Route.get("/api/datafeed", OpsHandlers.DataFeedInfo.class));
        routes.add(Route.get("/api/heartbeat/status", OpsHandlers.HeartbeatStatus.class));

        // ── data-pack（公共数据打包 / 还原）────────────────────
        routes.add(Route.post("/api/admin/export-datapack", com.jujin.harness.app.ops.handler.OpsHandlers.DataPackExport.class));
        // 用户数据导出（loopback / admin token；附件下载）
        routes.add(Route.get("/api/export/chat", com.jujin.harness.app.export.ExportHandlers.ChatExport.class));
        routes.add(Route.get("/api/export/diagnosis", com.jujin.harness.app.export.ExportHandlers.DiagnosisExport.class));
        routes.add(Route.get("/api/export/portfolio", com.jujin.harness.app.export.ExportHandlers.PortfolioExport.class));
        routes.add(Route.get("/api/export/backtest", com.jujin.harness.app.export.ExportHandlers.BacktestExport.class));
        routes.add(Route.post("/api/admin/import-datapack", com.jujin.harness.app.ops.handler.OpsHandlers.DataPackImport.class));

        // ── 分析层（DuckDB/Parquet）：状态 + 触发导出 ───────────
        routes.add(Route.get("/api/analytics/status", AnalyticsHandlers.Status.class));
        routes.add(Route.post("/api/admin/analytics/export", AnalyticsHandlers.Export.class));
    }

    /** GET /api/runtime/description — 应用级运行时描述（状态/profiles/配置键名/容器组合）。 */
    public static final class Description implements com.jujin.freeway.http.route.RouteHandler {
        private final RuntimeInfoService info;
        public Description(@com.jujin.freeway.ioc.annotation.Inject RuntimeInfoService info) { this.info = info; }
        @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {
            ctx.sendJson(200, info.appDescription());
        }
    }

    /** GET /api/runtime/build-info — 版本/commit/分支/构建时间/脏标记。 */
    public static final class BuildInfoRoute implements com.jujin.freeway.http.route.RouteHandler {
        private final RuntimeInfoService info;
        public BuildInfoRoute(@com.jujin.freeway.ioc.annotation.Inject RuntimeInfoService info) { this.info = info; }
        @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {
            ctx.sendJson(200, info.buildInfo());
        }
    }

    /** GET /api/roles — 诊断角色目录（RoleCatalog：id/身份/显示名/职责/权限）。 */
    public static final class Roles implements com.jujin.freeway.http.route.RouteHandler {
        @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {
            var roles = com.jujin.harness.diagnosis.role.RoleCatalog.ALL.stream()
                .map(r -> java.util.Map.of(
                    "id", r.id(), "identity", r.identity(),
                    "displayName", r.displayName(), "duty", r.duty(),
                    "right", r.right().name() + "：" + r.right().text()))
                .toList();
            ctx.sendJson(200, java.util.Map.of("roles", roles));
        }
    }

    /** GET /api/routes — 已注册路由身份清单（method+path，声明序）。 */
    public static final class Routes implements com.jujin.freeway.http.route.RouteHandler {
        private final RuntimeInfoService info;
        public Routes(@com.jujin.freeway.ioc.annotation.Inject RuntimeInfoService info) { this.info = info; }
        @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {
            ctx.sendJson(200, info.routes());
        }
    }
}
