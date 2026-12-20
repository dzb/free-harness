package com.jujin.harness.app.ops.handler;

import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.app.ops.AnalyticsExportService;
import com.jujin.harness.app.ops.MaintenanceGuard;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 分析层运维路由（OpsModule）：GET /api/analytics/status、POST /api/admin/analytics/export。 */
public final class AnalyticsHandlers {

    private AnalyticsHandlers() {}

    /** GET /api/analytics/status — manifest / 新鲜度 / 导出器 / 任务状态（admin 鉴权）。 */
    public static final class Status implements RouteHandler {
        private final AnalyticsExportService svc;
        private final AdminAuth admin;

        public Status(@Inject AnalyticsExportService svc, @Inject AdminAuth admin) {
            this.svc = svc;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            ctx.sendJson(200, svc.status());
        }
    }

    /** POST /api/admin/analytics/export — 触发异步导出（可选 datasets 子集）。 */
    public static final class Export implements RouteHandler {
        private final AnalyticsExportService svc;
        private final AdminAuth admin;

        public Export(@Inject AnalyticsExportService svc, @Inject AdminAuth admin) {
            this.svc = svc;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            List<String> datasets;
            try {
                datasets = parseDatasets(ctx);
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
                return;
            }
            try {
                var job = svc.trigger(datasets);
                ctx.sendJson(202, job.toMap());
            } catch (MaintenanceGuard.MaintenanceRejectedException e) {
                ctx.sendJson(503, Map.of("error", errorMessage(e), "retryAfter", "30s"));
            } catch (AnalyticsExportService.ExporterUnavailableException e) {
                ctx.sendJson(503, Map.of("error", errorMessage(e)));
            } catch (IllegalStateException e) {
                ctx.sendJson(409, Map.of("error", errorMessage(e)));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }

        private static List<String> parseDatasets(HttpExchange ctx) throws Exception {
            String q = queryParam(ctx, "datasets");
            if (q != null && !q.isBlank()) {
                return splitDatasets(q);
            }
            String body = ctx.bodyText();
            if (body == null || body.isBlank()) return List.of();
            var obj = JsonUtils.parseObject(body);
            if (obj == null) throw new IllegalArgumentException("请求体不是合法 JSON");
            var raw = obj.get("datasets");
            if (raw == null) return List.of();
            if (raw instanceof String s) return splitDatasets(s);
            var arr = obj.getArray("datasets");
            if (arr == null) throw new IllegalArgumentException("datasets 应为字符串数组或逗号分隔字符串");
            var out = new ArrayList<String>();
            for (int i = 0; i < arr.size(); i++) {
                String s = arr.getString(i);
                if (s != null && !s.isBlank()) out.add(s.strip());
            }
            return out;
        }

        private static List<String> splitDatasets(String raw) {
            var out = new ArrayList<String>();
            for (String s : raw.split(",")) {
                if (!s.isBlank()) out.add(s.strip());
            }
            return out;
        }
    }
}
