package com.jujin.harness.analysis;

import com.jujin.harness.analysis.handler.MemoryHandlers;
import com.jujin.harness.analysis.handler.SearchHandlers;
import com.jujin.harness.analysis.handler.OpsHandlers;
import com.jujin.harness.analysis.handler.SystemHandlers;
import com.jujin.harness.analysis.handler.ToolHandlers;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * 运维与观测面 — 从 {@link AnalysisModule} 拆出的独立装配单元（2026-11-08 基石版）。
 *
 * <p>职责：agent 工具面观测（能力池 / MCP servers）、记忆读删、验证账本、
 * 全文检索（诊断历史 FTS）、系统统计与健康聚合、data-pack 导出导入。
 *
 * <p>这些都是"运维/观测"关注点：不参与诊断编排，也不参与回测计算。集中在一处
 * 让 {@code AnalysisModule} 专注诊断。
 *
 * <p>注：{@code POST /api/memory/{code}/reflect} 需要 {@link AnalyseGraph}，
 * 该路由依赖诊断模块的绑定（两模块同装时容器解析）。
 */
public final class OpsModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        b.bind(DataPackService.class).to(DataPackService.class);

        var routes = b.contribute(Route.class);

        // ── agent 工具面观测 / MCP 管理 ─────────────────────────
        routes.add(Route.get("/api/tools", ToolHandlers.ListTools.class));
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
        routes.add(Route.get("/api/memory/{code}", MemoryHandlers.MemoryGet.class));
        routes.add(Route.delete("/api/memory/{code}", MemoryHandlers.MemoryDelete.class));
        routes.add(Route.post("/api/memory/{code}/reflect", MemoryHandlers.MemoryReflect.class));

        // ── 检索（通用 + 诊断历史 FTS）────────────────────────
        routes.add(Route.get("/api/search", SearchHandlers.Search.class));
        routes.add(Route.get("/api/diagnosis/search", SearchHandlers.DiagnosisSearch.class));

        // ── 系统统计 / 健康 ───────────────────────────────────
        routes.add(Route.get("/api/analysis/stats", SystemHandlers.Stats.class));
        routes.add(Route.get("/api/analysis/latest", SystemHandlers.Latest.class));
        routes.add(Route.get("/api/health/all", SystemHandlers.FullHealth.class));
        routes.add(Route.get("/api/datafeed", OpsHandlers.DataFeedInfo.class));
        routes.add(Route.get("/api/heartbeat/status", OpsHandlers.HeartbeatStatus.class));

        // ── data-pack（公共数据打包 / 还原）────────────────────
        routes.add(Route.post("/api/admin/export-datapack", com.jujin.harness.analysis.handler.OpsHandlers.DataPackExport.class));
        routes.add(Route.post("/api/admin/import-datapack", com.jujin.harness.analysis.handler.OpsHandlers.DataPackImport.class));
    }
}
