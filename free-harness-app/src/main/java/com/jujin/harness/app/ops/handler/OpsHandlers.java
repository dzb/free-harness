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
        public DataPackExport(@Inject com.jujin.harness.app.ops.DataPackService svc) { this.svc = svc; }
        @Override public void handle(HttpExchange ctx) throws Exception {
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
        public DataPackImport(@Inject com.jujin.harness.app.ops.DataPackService svc) { this.svc = svc; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            String path = body != null ? body.getString("path") : null;
            if (path == null || path.isBlank()) {
                ctx.sendJson(400, Map.of("error", "path required")); return;
            }
            try {
                var backup = svc.importPack(java.nio.file.Path.of(path));
                ctx.sendJson(200, Map.of("imported", true, "backupDir", backup.toString()));
            } catch (IllegalArgumentException | SecurityException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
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
}
