package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 自定义评分画像 + 因子筛选 HTTP 面（E3）。 */
public final class FactorProfileHandlers {

    private FactorProfileHandlers() {}

    /** POST /api/factors/profiles */
    public static final class Create implements RouteHandler {
        private final CustomScoringProfileStore store;
        private final AdminAuth auth;

        public Create(@Inject CustomScoringProfileStore store, @Inject AdminAuth auth) {
            this.store = store;
            this.auth = auth;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            JsonObject body;
            try {
                body = JsonUtils.parseObject(ctx.bodyText());
            } catch (RuntimeException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", "JSON body 非法"));
                return;
            }
            if (body == null) {
                ctx.sendJson(400, Map.of("ok", false, "error", "JSON body required"));
                return;
            }
            try {
                String id = body.getString("id");
                String name = body.getString("name");
                var weights = new LinkedHashMap<String, Double>();
                if (body.getObject("weights") != null) {
                    var w = body.getObject("weights");
                    for (String k : w.keySet()) {
                        Object v = w.get(k);
                        if (!(v instanceof Number n)) {
                            throw new IllegalArgumentException("weight 必须是数字: " + k);
                        }
                        weights.put(k, n.doubleValue());
                    }
                }
                var profile = store.create(new CustomScoringProfile(id, name, weights));
                var created = new LinkedHashMap<String, Object>();
                created.put("ok", true);
                created.put("profile", json(profile));
                created.put("fingerprint", CustomScoringProfileStore.fingerprint(profile));
                ctx.sendJson(201, created);
            } catch (CustomScoringProfileStore.ConflictException e) {
                ctx.sendJson(409, Map.of("ok", false, "error", e.getMessage()));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("ok", false, "error", "存储失败: " + e.getMessage()));
            }
        }
    }

    /** GET /api/factors/profiles/{id} */
    public static final class Get implements RouteHandler {
        private final CustomScoringProfileStore store;
        private final AdminAuth auth;
        public Get(@Inject CustomScoringProfileStore store, @Inject AdminAuth auth) {
            this.store = store;
            this.auth = auth;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = com.jujin.harness.market.DataUtils.pathVar(ctx, "id");
            var profile = store.get(id);
            if (profile == null) {
                ctx.sendJson(404, Map.of("ok", false, "error", "画像不存在: " + id));
                return;
            }
            var resp = new java.util.LinkedHashMap<String, Object>();
            resp.put("ok", true);
            resp.put("profile", json(profile));
            resp.put("fingerprint", CustomScoringProfileStore.fingerprint(profile));
            ctx.sendJson(200, resp);
        }
    }

    /** PUT /api/factors/profiles/{id} */
    public static final class Update implements RouteHandler {
        private final CustomScoringProfileStore store;
        private final AdminAuth auth;
        public Update(@Inject CustomScoringProfileStore store, @Inject AdminAuth auth) {
            this.store = store;
            this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = com.jujin.harness.market.DataUtils.pathVar(ctx, "id");
            JsonObject body;
            try {
                body = JsonUtils.parseObject(ctx.bodyText());
            } catch (RuntimeException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", "JSON body 非法"));
                return;
            }
            if (body == null) {
                ctx.sendJson(400, Map.of("ok", false, "error", "JSON body required"));
                return;
            }
            try {
                String bodyId = body.getString("id");
                if (bodyId != null && !bodyId.isBlank() && !bodyId.equals(id)) {
                    ctx.sendJson(400, Map.of("ok", false, "error", "body id 与路径不一致"));
                    return;
                }
                var weights = new LinkedHashMap<String, Double>();
                if (body.getObject("weights") != null) {
                    var w = body.getObject("weights");
                    for (String k : w.keySet()) {
                        Object v = w.get(k);
                        if (!(v instanceof Number n)) {
                            throw new IllegalArgumentException("weight 必须是数字: " + k);
                        }
                        weights.put(k, n.doubleValue());
                    }
                }
                var updated = store.update(new CustomScoringProfile(id,
                    body.getString("name"), weights));
                if (updated == null) {
                    ctx.sendJson(404, Map.of("ok", false, "error", "画像不存在: " + id));
                    return;
                }
                var resp = new LinkedHashMap<String, Object>();
                resp.put("ok", true);
                resp.put("profile", json(updated));
                resp.put("fingerprint", CustomScoringProfileStore.fingerprint(updated));
                ctx.sendJson(200, resp);
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("ok", false, "error", "存储失败: " + e.getMessage()));
            }
        }
    }

    /** DELETE /api/factors/profiles/{id} */
    public static final class Delete implements RouteHandler {
        private final CustomScoringProfileStore store;
        private final AdminAuth auth;
        public Delete(@Inject CustomScoringProfileStore store, @Inject AdminAuth auth) {
            this.store = store;
            this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = com.jujin.harness.market.DataUtils.pathVar(ctx, "id");
            boolean deleted = store.delete(id);
            if (!deleted) {
                ctx.sendJson(404, Map.of("ok", false, "error", "画像不存在: " + id));
                return;
            }
            ctx.sendJson(200, Map.of("ok", true, "deleted", true));
        }
    }

    /** GET /api/factors/profiles */
    public static final class ListAll implements RouteHandler {
        private final CustomScoringProfileStore store;
        private final AdminAuth auth;
        public ListAll(@Inject CustomScoringProfileStore store, @Inject AdminAuth auth) {
            this.store = store;
            this.auth = auth;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            List<Map<String, Object>> items = store.list().stream()
                .map(FactorProfileHandlers::json).toList();
            ctx.sendJson(200, Map.of("ok", true, "count", items.size(), "profiles", items));
        }
    }

    /** GET /api/screen/factor?profileId=&date=&minScore=&limit= */
    public static final class ScreenFactor implements RouteHandler {
        private final CustomScreenService screen;
        private final AdminAuth auth;
        public ScreenFactor(@Inject CustomScreenService screen, @Inject AdminAuth auth) {
            this.screen = screen;
            this.auth = auth;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String profileId = ctx.queryParam("profileId").orElse("");
            String date = ctx.queryParam("date").orElse("");
            if (profileId.isBlank() || date.isBlank()) {
                ctx.sendJson(400, Map.of("ok", false, "error", "profileId/date 必填"));
                return;
            }
            Double minScore = null;
            Integer limit = null;
            try {
                if (ctx.queryParam("minScore").isPresent()) {
                    minScore = Double.parseDouble(ctx.queryParam("minScore").get());
                }
                if (ctx.queryParam("limit").isPresent()) {
                    limit = Integer.parseInt(ctx.queryParam("limit").get());
                    if (limit < 1 || limit > 100) {
                        ctx.sendJson(400, Map.of("ok", false, "error", "limit 需在 1-100"));
                        return;
                    }
                }
            } catch (NumberFormatException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", "minScore/limit 需为数字"));
                return;
            }
            Map<String, Object> result;
            try {
                var params = FactorParams.parse(ctx.queryParam("params").orElse(null));
                result = screen.screen(profileId, date, minScore, limit, params);
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (result == null) {
                ctx.sendJson(404, Map.of("ok", false, "error", "画像不存在: " + profileId));
                return;
            }
            ctx.sendJson(200, result);
        }
    }

    private static Map<String, Object> json(CustomScoringProfile p) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", p.id());
        m.put("name", p.name());
        m.put("weights", p.weights());
        return m;
    }
}
