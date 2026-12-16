package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.strategy.spec.StrategyRegistry;
import com.jujin.harness.strategy.spec.StrategySpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** StrategySpec HTTP 管理面（E6）：/api/strategies；AdminAuth.requireStrict；body malformed→400。 */
public final class StrategyHandlers {

    private StrategyHandlers() {}

    private static JsonObject body(HttpExchange ctx) {
        String text;
        try {
            text = ctx.bodyText();
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("读取 body 失败: " + e.getMessage());
        }
        if (text == null || text.isBlank()) return null;
        JsonObject parsed;
        try {
            parsed = JsonUtils.parseObject(text);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("JSON body 非法");
        }
        if (parsed == null) throw new IllegalArgumentException("JSON body 非法");
        return parsed;
    }

    private static StrategySpec specOf(JsonObject b, String pathId) {
        if (b == null) throw new IllegalArgumentException("JSON body required");
        Map<String, Object> m = b.toMap();
        Object bodyId = m.get("id");
        if (pathId != null) {
            if (bodyId != null && !String.valueOf(bodyId).isBlank()
                && !pathId.equals(String.valueOf(bodyId))) {
                throw new IllegalArgumentException("body id 与路径不一致: " + bodyId
                    + " vs " + pathId);
            }
            m.put("id", pathId);
        }
        var spec = StrategySpec.fromMap(m);
        if (spec == null) throw new IllegalArgumentException("id/baseStrategy 必填");
        return spec;
    }

    private static int statusOf(String code) {
        if (code == null) return 400;
        return switch (code) {
            case "NOT_FOUND" -> 404;
            case "CONFLICT" -> 409;
            case "STORE_ERROR" -> 500;
            default -> 400;
        };
    }

    private static void sendResult(HttpExchange ctx, StrategyRegistry.Result r, int okStatus)
            throws Exception {
        if (r.ok()) {
            var out = new LinkedHashMap<String, Object>();
            out.put("ok", true);
            out.put("strategy", r.spec().toJson());
            ctx.sendJson(okStatus, out);
            return;
        }
        ctx.sendJson(statusOf(r.code()), Map.of("ok", false, "code", r.code(),
            "error", r.message() == null ? r.code() : r.message()));
    }

    private static void bad(HttpExchange ctx, String message) throws Exception {
        ctx.sendJson(400, Map.of("ok", false, "error", message));
    }

    public static final class ListStrategies implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public ListStrategies(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            var list = reg.list();
            var items = new ArrayList<Map<String, Object>>();
            for (var s : list) items.add(s.toJson());
            var out = new LinkedHashMap<String, Object>();
            out.put("ok", true);
            out.put("count", items.size());
            out.put("strategies", items);
            ctx.sendJson(200, out);
        }
    }

    public static final class GetStrategy implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public GetStrategy(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            var spec = reg.get(id);
            if (spec == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND",
                    "error", "策略不存在: " + id));
                return;
            }
            var out = new LinkedHashMap<String, Object>();
            out.put("ok", true);
            out.put("strategy", spec.toJson());
            ctx.sendJson(200, out);
        }
    }

    public static final class CreateStrategy implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public CreateStrategy(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            StrategySpec spec;
            try {
                spec = specOf(body(ctx), null);
            } catch (IllegalArgumentException e) {
                bad(ctx, e.getMessage());
                return;
            }
            sendResult(ctx, reg.create(spec), 201);
        }
    }

    public static final class UpdateStrategy implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public UpdateStrategy(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            StrategySpec spec;
            try {
                spec = specOf(body(ctx), id);
            } catch (IllegalArgumentException e) {
                bad(ctx, e.getMessage());
                return;
            }
            sendResult(ctx, reg.update(id, spec), 200);
        }
    }

    public static final class DeleteStrategy implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public DeleteStrategy(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            var r = reg.delete(id);
            if (r.ok()) {
                ctx.sendJson(200, Map.of("ok", true, "deleted", true));
                return;
            }
            sendResult(ctx, r, 200);
        }
    }
}
