package com.jujin.harness.app.backtest.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.backtest.FactorPanelBuildService;

import java.time.LocalDate;
import java.util.Map;

/** 因子面板预构建/状态 — 运维接口。 */
public final class FactorPanelHandlers {

    private FactorPanelHandlers() {}

    /** POST /api/admin/factor-panel/build?from=&to=&lag=90 — 异步预构建。 */
    public static final class Build implements RouteHandler {
        private final FactorPanelBuildService service;
        public Build(@Inject FactorPanelBuildService service) { this.service = service; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                String from = ctx.queryParam("from").orElse(null);
                String to = ctx.queryParam("to").orElse(null);
                int lag = intParam(ctx, "lag", 90);
                if (from == null || to == null) {
                    ctx.sendJson(400, Map.of("error", "from/to 必填，格式 yyyy-MM-dd"));
                    return;
                }
                var job = service.submit(LocalDate.parse(from), LocalDate.parse(to), lag);
                ctx.sendJson(202, job.toJson());
            } catch (java.time.format.DateTimeParseException
                     | IllegalArgumentException bad) {
                ctx.sendJson(400, Map.of("error", bad.getMessage()));
            } catch (IllegalStateException busy) {
                ctx.sendJson(409, Map.of("error", busy.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** GET /api/admin/factor-panel/build/progress — 当前/最近一次构建状态。 */
    public static final class Progress implements RouteHandler {
        private final FactorPanelBuildService service;
        public Progress(@Inject FactorPanelBuildService service) { this.service = service; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            var job = service.current();
            ctx.sendJson(200, job != null ? job.toJson() : Map.of("job", null));
        }
    }

    /** GET /api/admin/factor-panel/status?lag=90 — 面板覆盖/占用/版本。 */
    public static final class Status implements RouteHandler {
        private final FactorPanelBuildService service;
        public Status(@Inject FactorPanelBuildService service) { this.service = service; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                ctx.sendJson(200, service.status(intParam(ctx, "lag", 90)));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** POST /api/admin/factor-panel/invalidate — 递增数据修订号，旧面板立即失效。 */
    public static final class Invalidate implements RouteHandler {
        private final FactorPanelBuildService service;
        public Invalidate(@Inject FactorPanelBuildService service) { this.service = service; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                ctx.sendJson(200, service.invalidate());
            } catch (IllegalStateException busy) {
                ctx.sendJson(409, Map.of("error", busy.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    private static int intParam(HttpExchange ctx, String name, int dft) {
        return ctx.queryParam(name).map(v -> {
            try { return Integer.parseInt(v); } catch (NumberFormatException e) { return dft; }
        }).orElse(dft);
    }

    private static String errorMessage(Throwable e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }
}
