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
        private final com.jujin.harness.app.ops.AdminAuth auth;
        public Build(@Inject FactorPanelBuildService service,
                     @Inject com.jujin.harness.app.ops.AdminAuth auth) {
            this.service = service;
            this.auth = auth;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.require(ctx)) return;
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
        private final com.jujin.harness.app.ops.AdminAuth auth;
        public Progress(@Inject FactorPanelBuildService service,
                        @Inject com.jujin.harness.app.ops.AdminAuth auth) {
            this.service = service;
            this.auth = auth;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.require(ctx)) return;
            var job = service.current();
            ctx.sendJson(200, job != null ? job.toJson() : Map.of("job", null));
        }
    }

    /** GET /api/admin/factor-panel/status?lag=90 — 面板覆盖/占用/版本。 */
    public static final class Status implements RouteHandler {
        private final FactorPanelBuildService service;
        private final com.jujin.harness.app.ops.AdminAuth auth;
        public Status(@Inject FactorPanelBuildService service,
                      @Inject com.jujin.harness.app.ops.AdminAuth auth) {
            this.service = service;
            this.auth = auth;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.require(ctx)) return;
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
        private final com.jujin.harness.app.ops.AdminAuth auth;
        public Invalidate(@Inject FactorPanelBuildService service,
                          @Inject com.jujin.harness.app.ops.AdminAuth auth) {
            this.service = service;
            this.auth = auth;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.require(ctx)) return;
            try {
                ctx.sendJson(200, service.invalidate());
            } catch (IllegalStateException busy) {
                ctx.sendJson(409, Map.of("error", busy.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** POST /api/admin/factor-panel/cleanup[?maxBytes=N] — 自定义面板容量裁剪/陈旧 tmp 清理。 */
    public static final class Cleanup implements RouteHandler {
        private final com.jujin.harness.factor.panel.CustomFactorPanelStore store;
        private final com.jujin.harness.app.ops.AdminAuth auth;

        public Cleanup(@Inject com.jujin.harness.factor.panel.CustomFactorPanelStore store,
                       @Inject com.jujin.harness.app.ops.AdminAuth auth) {
            this.store = store;
            this.auth = auth;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.require(ctx)) return;
            long maxBytes;
            String raw = ctx.queryParam("maxBytes").orElse(null);
            if (raw == null) {
                maxBytes = com.jujin.harness.factor.panel.CustomFactorPanelStore
                    .configuredMaxBytes();
            } else {
                try {
                    maxBytes = Long.parseLong(raw.strip());
                } catch (NumberFormatException e) {
                    ctx.sendJson(400, Map.of("error", "maxBytes 必须为非负整数"));
                    return;
                }
                if (maxBytes < 0) {
                    ctx.sendJson(400, Map.of("error", "maxBytes 必须为非负整数"));
                    return;
                }
            }
            try {
                if (com.jujin.harness.app.ops.MaintenanceGuard.active()) {
                    ctx.sendJson(409, Map.of("error", "系统维护中（"
                        + com.jujin.harness.app.ops.MaintenanceGuard.reason()
                        + "），跳过清理"));
                    return;
                }
                var result = store.cleanup(maxBytes);
                if (result.get("skipped") != null) {
                    ctx.sendJson(409, Map.of("error", String.valueOf(result.get("skipped"))));
                    return;
                }
                ctx.sendJson(200, result);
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
