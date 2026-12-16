package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.factor.dsl.DslStatus;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.strategy.spec.StrategyRegistry;
import com.jujin.harness.strategy.spec.StrategySpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** StrategySpec HTTP 管理面（E6/E8）：/api/strategies；AdminAuth.requireStrict；body malformed→400。 */
public final class StrategyHandlers {

    private StrategyHandlers() {}

    private static JsonObject readBody(HttpExchange ctx) {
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

    private static Integer versionOf(HttpExchange ctx) {
        var q = ctx.queryParam("version");
        if (q.isEmpty() || q.get().isBlank()) return null;
        String s = q.get().strip();
        if (!s.matches("[0-9]+")) throw new IllegalArgumentException("version 必须为正整数");
        long v;
        try { v = Long.parseLong(s); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("version 必须为正整数"); }
        if (v < 1 || v > Integer.MAX_VALUE) throw new IllegalArgumentException("version 必须为正整数");
        return (int) v;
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

    private static void notFound(HttpExchange ctx, String message) throws Exception {
        ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", message));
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
            Integer version;
            try { version = versionOf(ctx); }
            catch (IllegalArgumentException e) { bad(ctx, e.getMessage()); return; }
            var spec = version == null ? reg.get(id) : reg.get(id, version);
            if (spec == null) {
                notFound(ctx, "策略不存在: " + id + (version == null ? "" : "@" + version));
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
                spec = specOf(readBody(ctx), null);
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
                spec = specOf(readBody(ctx), id);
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
                var out = new LinkedHashMap<String, Object>();
                out.put("ok", true);
                out.put("deleted", true);
                out.put("version", r.spec().version());
                ctx.sendJson(200, out);
                return;
            }
            sendResult(ctx, r, 200);
        }
    }

    /** POST /api/strategies/{id}/versions：基于最新版本叠加 body 字段，新建下一 DRAFT 版本。 */
    public static final class CreateVersion implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public CreateVersion(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            var latest = reg.get(id);
            if (latest == null) { notFound(ctx, "策略不存在: " + id); return; }
            JsonObject b;
            try { b = readBody(ctx); }
            catch (IllegalArgumentException e) { bad(ctx, e.getMessage()); return; }
            Map<String, Object> base = latest.toJson();
            if (b != null) {
                Object bodyId = b.get("id");
                if (bodyId != null && !String.valueOf(bodyId).isBlank()
                    && !id.equals(String.valueOf(bodyId))) {
                    bad(ctx, "body id 与路径不一致: " + bodyId + " vs " + id);
                    return;
                }
                var bm = b.toMap();
                for (String k : List.of("name", "description", "baseStrategy", "profileId",
                        "profileFingerprint", "params", "strategyParams", "tags")) {
                    if (bm.containsKey(k)) base.put(k, bm.get(k));
                }
                // 改了 profileId/params 且未显式给 profileFingerprint 时，丢弃旧指纹由 registry 重新计算
                if ((bm.containsKey("profileId") || bm.containsKey("params"))
                    && !bm.containsKey("profileFingerprint")) {
                    base.remove("profileFingerprint");
                }
            }
            base.put("id", id);
            StrategySpec spec;
            try { spec = StrategySpec.fromMap(base); }
            catch (RuntimeException e) { spec = null; }
            if (spec == null) { bad(ctx, "策略字段非法"); return; }
            sendResult(ctx, reg.createVersion(id, spec), 201);
        }
    }

    /** POST /api/strategies/{id}/publish?version=N（缺省最新 DRAFT）。 */
    public static final class PublishVersion implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public PublishVersion(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            Integer version;
            try { version = versionOf(ctx); }
            catch (IllegalArgumentException e) { bad(ctx, e.getMessage()); return; }
            if (version == null) {
                var versions = reg.versions(id);
                if (versions.isEmpty()) { notFound(ctx, "策略不存在: " + id); return; }
                for (var s : versions) {
                    if (s.status() == DslStatus.DRAFT
                        && (version == null || s.version() > version)) version = s.version();
                }
                if (version == null) {
                    bad(ctx, "没有可发布的 DRAFT 版本: " + id);
                    return;
                }
            }
            sendResult(ctx, reg.publish(id, version), 200);
        }
    }

    /** POST /api/strategies/{id}/retire?version=N（缺省最新版本）。 */
    public static final class RetireVersion implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public RetireVersion(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            Integer version;
            try { version = versionOf(ctx); }
            catch (IllegalArgumentException e) { bad(ctx, e.getMessage()); return; }
            if (version == null) {
                var latest = reg.get(id);
                if (latest == null) { notFound(ctx, "策略不存在: " + id); return; }
                version = latest.version();
            }
            sendResult(ctx, reg.retire(id, version), 200);
        }
    }

    public static final class GcPreview implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public GcPreview(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            ctx.sendJson(200, reg.gcPreview());
        }
    }

    public static final class Gc implements RouteHandler {
        private final StrategyRegistry reg;
        private final AdminAuth auth;
        public Gc(@Inject StrategyRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            JsonObject b;
            try { b = readBody(ctx); }
            catch (IllegalArgumentException e) { bad(ctx, e.getMessage()); return; }
            if (b == null || !(b.get("dryRun") instanceof Boolean dryRun)) {
                bad(ctx, "dryRun 必须为显式 boolean");
                return;
            }
            String actor = b.getString("actor");
            ctx.sendJson(200, reg.gc(dryRun, actor == null ? "admin" : actor));
        }
    }
}
