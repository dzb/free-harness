package com.jujin.harness.app.ops.handler;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.market.DataFeed;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运维路由（datapack 导入导出 / 数据面 health，OpsModule）。
 */
public final class OpsHandlers {

    private OpsHandlers() {}

    /** POST /api/admin/export-datapack — 导出公共数据 zip。 */
    public static final class DataPackExport implements RouteHandler {
        private final com.jujin.harness.app.ops.DataPackService svc;
        private final com.jujin.harness.app.ops.AdminAuth admin;
        public DataPackExport(@Inject com.jujin.harness.app.ops.DataPackService svc,
                              @Inject com.jujin.harness.app.ops.AdminAuth admin) {
            this.svc = svc;
            this.admin = admin;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            try {
                var pack = svc.export();
                ctx.sendJson(200, Map.of("exported", true, "path", pack.toString(),
                    "sizeBytes", java.nio.file.Files.size(pack)));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** POST /api/admin/import-datapack — 导入 data-pack zip（body: {path: "..."}）。 */
    public static final class DataPackImport implements RouteHandler {
        private final com.jujin.harness.app.ops.DataPackService svc;
        private final com.jujin.harness.app.ops.AdminAuth admin;
        public DataPackImport(@Inject com.jujin.harness.app.ops.DataPackService svc,
                              @Inject com.jujin.harness.app.ops.AdminAuth admin) {
            this.svc = svc;
            this.admin = admin;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            String path = body != null ? body.getString("path") : null;
            if (path == null || path.isBlank()) {
                ctx.sendJson(400, Map.of("error", "path required")); return;
            }
            // A16：只允许 dataRoot 下的路径（outputs/downloads/任意子目录）——管理端点
            // 不接受任意本地路径（避免被当作"读出任意文件并覆盖市场库"的通道）
            java.nio.file.Path candidate;
            try {
                candidate = java.nio.file.Path.of(path).toAbsolutePath().normalize();
            } catch (Exception e) {
                ctx.sendJson(400, Map.of("error", "非法路径: " + path)); return;
            }
            var dataRoot = com.jujin.harness.kernel.DataLayout.dataRoot().toAbsolutePath().normalize();
            if (!candidate.startsWith(dataRoot)) {
                ctx.sendJson(403, Map.of("error",
                    "只允许导入 " + dataRoot + " 下的文件", "path", path));
                return;
            }
            try {
                var result = svc.importPack(candidate);
                ctx.sendJson(200, Map.of(
                    "imported", true,
                    "backupDir", result.backupDir().toString(),
                    // 主库换库后 freeway Database 单例池不可重开——前端据此提示重启
                    "restartRequired", result.dbReplaced()));
            } catch (IllegalArgumentException | SecurityException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException e) {
                ctx.sendJson(503, Map.of("error", e.getMessage(), "retryAfter", "30s"));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** GET /api/heartbeat/status — 心跳观测面（状态文件快照 + in-flight）。 */
    public static final class HeartbeatStatus implements RouteHandler {
        private final com.jujin.harness.diagnosis.experience.AgentHeartbeat heartbeat;
        public HeartbeatStatus(@Inject com.jujin.harness.diagnosis.experience.AgentHeartbeat heartbeat) {
            this.heartbeat = heartbeat;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, heartbeat.status());
        }
    }

    public static final class DataFeedInfo implements RouteHandler {
        private final DataFeed dataFeed;
        private final LlmReadiness llm;
        public DataFeedInfo(@Inject DataFeed dataFeed, @Inject LlmReadiness llm) { this.llm = llm; this.dataFeed = dataFeed; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            if ("adapters".equals(queryParam(ctx, "detail"))) {
                ctx.sendJson(200, dataFeed.adapterHealth());
                return;
            }
            var health = dataFeed.healthCheck();
            var info = new LinkedHashMap<String, Object>();
            info.put("markets", List.of("CN"));
            info.put("adapterCount", health.size());
            info.put("topics", health);
            ctx.sendJson(200, info);
        }
    }

    /**
     * GET /api/data/sources — 数据源健康台账：每 (source, op) 一行
     * （successRate / p50 / p95 / 连续失败 / 冷却 / available）。
     */
    public static final class SourceHealthStatus implements RouteHandler {
        private final com.jujin.harness.app.ops.AdminAuth admin;

        public SourceHealthStatus(@Inject com.jujin.harness.app.ops.AdminAuth admin) {
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            ctx.sendJson(200, java.util.Map.of("sources",
                com.jujin.harness.market.health.SourceHealth.snapshot()));
        }
    }
}
