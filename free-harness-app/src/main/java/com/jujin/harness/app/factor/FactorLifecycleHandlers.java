package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.factor.dsl.DslArtifact;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.dsl.FactorDslValidationService;
import com.jujin.harness.market.DataUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** DSL 生命周期管理面（E5c-3）：/api/factors/**；全部走 AdminAuth.requireStrict，不新增 chat 工具。 */
public final class FactorLifecycleHandlers {

    private FactorLifecycleHandlers() {}

    private static Map<String, Object> artifactResp(DslArtifact a) {
        var m = new LinkedHashMap<String, Object>(a.toMap());
        m.put("ok", true);
        m.put("factor", a.toMap());
        return m;
    }

    private static void sendResult(HttpExchange ctx, FactorDslRegistry.Result r, int okStatus)
            throws Exception {
        if (r.ok()) {
            ctx.sendJson(okStatus, artifactResp(r.artifact()));
            return;
        }
        ctx.sendJson(statusOf(r.code()), Map.of("ok", false, "code", r.code(),
            "error", r.message() == null ? r.code() : r.message()));
    }

    private static int statusOf(String code) {
        if (code == null) return 400;
        return switch (code) {
            case "NOT_FOUND" -> 404;
            case "IN_USE", "CONFLICT" -> 409;
            case "STORE_ERROR" -> 500;
            default -> 400;
        };
    }

    /** 读 JSON body：空/空白 body 返回 null；malformed/IO 错误抛 IllegalArgumentException（400）。 */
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

    /** version 严格正整数：拒绝小数/非数字/溢出/负数/0。 */
    private static int parseVersionStrict(Object raw) {
        if (raw == null) throw new IllegalArgumentException("version 必须为正整数");
        if (raw instanceof Double || raw instanceof Float) {
            throw new IllegalArgumentException("version 必须为正整数");
        }
        if (raw instanceof Number n && !(raw instanceof Integer || raw instanceof Long
                || raw instanceof Short || raw instanceof Byte
                || (raw instanceof java.math.BigDecimal bd && bd.scale() <= 0))) {
            throw new IllegalArgumentException("version 必须为正整数");
        }
        String s = raw instanceof Number n ? (raw instanceof java.math.BigDecimal bd
            ? bd.toBigIntegerExact().toString() : String.valueOf(n.longValue()))
            : String.valueOf(raw).strip();
        if (!s.matches("[0-9]+")) throw new IllegalArgumentException("version 必须为正整数");
        long v;
        try { v = Long.parseLong(s); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("version 必须为正整数"); }
        if (v < 1 || v > Integer.MAX_VALUE) throw new IllegalArgumentException("version 必须为正整数");
        return (int) v;
    }

    private static Integer versionOf(HttpExchange ctx, JsonObject body) {
        var q = ctx.queryParam("version");
        if (q.isPresent()) return parseVersionStrict(q.get());
        if (body != null && body.get("version") != null) {
            return parseVersionStrict(body.get("version"));
        }
        return null;
    }

    private static String strParam(HttpExchange ctx, JsonObject body, String name) {
        String q = ctx.queryParam(name).orElse(null);
        if (q != null && !q.isBlank()) return q;
        if (body != null && body.get("name") != null) { /* no-op */ }
        if (body != null) {
            var v = body.get(name);
            if (v != null) return String.valueOf(v);
        }
        return q;
    }

    private static Integer resolveVersion(FactorDslRegistry reg, String id, Integer version) {
        if (version != null) return version;
        var latest = reg.get(id, null);
        return latest != null ? latest.version() : null;
    }

    // ── 查询 ─────────────────────────────────────────────

    public static final class ListFactors implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public ListFactors(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String status = ctx.queryParam("status").orElse(null);
            if (status != null && !status.isBlank()
                && com.jujin.harness.factor.dsl.DslStatus.parse(status) == null) {
                ctx.sendJson(400, Map.of("ok", false, "error", "未知 status: " + status));
                return;
            }
            String tag = ctx.queryParam("tag").orElse(null);
            Integer limit = null;
            String rawLimit = ctx.queryParam("limit").orElse(null);
            if (rawLimit != null && !rawLimit.isBlank()) {
                try {
                    limit = Integer.parseInt(rawLimit.strip());
                    if (limit <= 0) throw new NumberFormatException();
                } catch (NumberFormatException e) {
                    ctx.sendJson(400, Map.of("ok", false, "error", "limit 必须为正整数"));
                    return;
                }
            }
            var list = reg.list(status, tag, limit);
            var factors = new ArrayList<Map<String, Object>>();
            for (var a : list) {
                var summary = a.toMap();
                summary.remove("source");
                factors.add(summary);
            }
            var out = new LinkedHashMap<String, Object>();
            out.put("ok", true);
            out.put("count", factors.size());
            out.put("factors", factors);
            ctx.sendJson(200, out);
        }
    }

    public static final class GetFactor implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public GetFactor(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            Integer version;
            try { version = versionOf(ctx, null); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            var a = reg.get(id, version);
            if (a == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND",
                    "error", "因子不存在: " + id + (version == null ? "" : "@" + version)));
                return;
            }
            ctx.sendJson(200, artifactResp(a));
        }
    }

    public static final class CreateFactor implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public CreateFactor(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            JsonObject b;
            try { b = body(ctx); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (b == null) {
                ctx.sendJson(400, Map.of("ok", false, "error", "JSON body required"));
                return;
            }
            String id = b.getString("id");
            String name = b.getString("name");
            String description = b.getString("description");
            String source = b.getString("source");
            if (name == null || name.isBlank() || name.length() > 80) {
                ctx.sendJson(400, Map.of("ok", false, "error", "name 长度需在 1-80"));
                return;
            }
            if (description != null && description.length() > 500) {
                ctx.sendJson(400, Map.of("ok", false, "error", "description 不能超过 500 字符"));
                return;
            }
            List<String> tags = List.of();
            if (b.getArray("tags") != null) {
                var list = new ArrayList<String>();
                for (Object o : b.getArray("tags").toList()) {
                    String t = o == null ? "" : String.valueOf(o);
                    if (t.isBlank() || t.length() > 32) {
                        ctx.sendJson(400, Map.of("ok", false,
                            "error", "tag 长度需在 1-32"));
                        return;
                    }
                    list.add(t);
                }
                if (list.size() > 10) {
                    ctx.sendJson(400, Map.of("ok", false, "error", "tags 不能超过 10 个"));
                    return;
                }
                tags = list;
            }
            if (id == null) {
                ctx.sendJson(400, Map.of("ok", false, "error", "id 必填"));
                return;
            }
            var r = reg.createDraft(id, name, description, source, tags, "admin");
            sendResult(ctx, r, 201);
        }
    }

    /** POST /api/factors/{id}/versions — create the next DRAFT from an existing factor. */
    public static final class CreateVersion implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public CreateVersion(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            JsonObject b;
            try { b = body(ctx); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage())); return;
            }
            if (b == null) {
                ctx.sendJson(400, Map.of("ok", false, "error", "JSON body required")); return;
            }
            var previous = reg.get(id, null);
            if (previous == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "因子不存在: " + id));
                return;
            }
            String source = b.getString("source");
            if (source == null || source.isBlank()) source = previous.source();
            String name = b.getString("name");
            if (name == null) name = previous.name();
            String description = b.getString("description");
            if (description == null) description = previous.description();
            List<String> tags = previous.tags();
            if (b.getArray("tags") != null) {
                tags = new ArrayList<>();
                for (Object o : b.getArray("tags").toList()) {
                    String t = o == null ? "" : String.valueOf(o);
                    if (t.isBlank() || t.length() > 32) {
                        ctx.sendJson(400, Map.of("ok", false, "error", "tag 长度需在 1-32"));
                        return;
                    }
                    tags.add(t);
                }
                if (tags.size() > 10) {
                    ctx.sendJson(400, Map.of("ok", false, "error", "tags 不能超过 10 个")); return;
                }
            }
            if (name == null || name.isBlank() || name.length() > 80) {
                ctx.sendJson(400, Map.of("ok", false, "error", "name 长度需在 1-80")); return;
            }
            if (description != null && description.length() > 500) {
                ctx.sendJson(400, Map.of("ok", false, "error", "description 不能超过 500 字符")); return;
            }
            sendResult(ctx, reg.createVersion(id, name, description, source, tags, "admin"), 201);
        }
    }

    public static final class Usage implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public Usage(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            Integer version;
            try { version = versionOf(ctx, null); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            var artifact = version == null ? reg.get(id, null) : reg.get(id, version);
            if (artifact == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND",
                    "error", "因子不存在: " + id + (version == null ? "" : "@" + version)));
                return;
            }
            var report = new LinkedHashMap<String, Object>(reg.usageReport(id, version));
            report.put("ok", true);
            report.put("items", reg.usage(id));
            ctx.sendJson(200, report);
        }
    }

    // ── 状态操作 ─────────────────────────────────────────

    /** POST /api/factors/{id}/validate — sample-validate a DRAFT and promote to VALIDATED. */
    public static final class Validate implements RouteHandler {
        private final FactorDslRegistry reg;
        private final FactorDslValidationService validation;
        private final AdminAuth auth;
        public Validate(@Inject FactorDslRegistry reg, @Inject FactorDslValidationService validation,
                        @Inject AdminAuth auth) {
            this.reg = reg; this.validation = validation; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            JsonObject b;
            Integer v;
            try {
                b = body(ctx);
                v = resolveVersion(reg, id, versionOf(ctx, b));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (v == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "因子不存在: " + id));
                return;
            }
            String start = strParam(ctx, b, "start");
            String end = strParam(ctx, b, "end");
            if (start == null || start.isBlank() || end == null || end.isBlank()) {
                ctx.sendJson(400, Map.of("ok", false, "error", "start/end 必填"));
                return;
            }
            Map<String, Object> params;
            List<String> codes = new ArrayList<>();
            Integer maxRows = null;
            try {
                params = FactorParams.parse(b == null ? null : b.get("params"));
                if (b != null && b.getArray("codes") != null) {
                    for (Object o : b.getArray("codes").toList()) {
                        if (o != null) codes.add(String.valueOf(o));
                    }
                }
                if (b != null) maxRows = b.getInt("maxRows");
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (codes.size() > FactorDslValidationService.MAX_CODES) {
                ctx.sendJson(400, Map.of("ok", false, "error",
                    "codes 最多 " + FactorDslValidationService.MAX_CODES + " 个"));
                return;
            }
            var report = validation.validateAndMark("custom:" + id + "@" + v, params, start, end,
                codes, strParam(ctx, b, "universe"), maxRows);
            if (!Boolean.TRUE.equals(report.get("ok"))) {
                ctx.sendJson(400, report);
                return;
            }
            ctx.sendJson(200, report);
        }
    }

    public static final class Publish implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public Publish(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            JsonObject b;
            Integer v;
            try { b = body(ctx); v = resolveVersion(reg, id, versionOf(ctx, b)); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (v == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "因子不存在: " + id));
                return;
            }
            sendResult(ctx, reg.publish(id, v), 200);
        }
    }

    public static final class Deprecate implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public Deprecate(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            JsonObject b;
            Integer v;
            try { b = body(ctx); v = resolveVersion(reg, id, versionOf(ctx, b)); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (v == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "因子不存在: " + id));
                return;
            }
            String reason = strParam(ctx, b, "reason");
            String replacement = strParam(ctx, b, "replacementRef");
            sendResult(ctx, reg.deprecate(id, v, reason, replacement), 200);
        }
    }

    public static final class Restore implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public Restore(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            JsonObject b;
            Integer v;
            try { b = body(ctx); v = resolveVersion(reg, id, versionOf(ctx, b)); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (v == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "因子不存在: " + id));
                return;
            }
            String validationId = strParam(ctx, b, "validationId");
            sendResult(ctx, reg.restore(id, v, validationId), 200);
        }
    }

    /** GET /api/factors/{id}/validation — read the persisted report referenced by validationId. */
    public static final class ValidationReport implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public ValidationReport(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            Integer version;
            try { version = versionOf(ctx, null); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage())); return;
            }
            var a = version == null ? reg.get(id, null) : reg.get(id, version);
            if (a == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "因子不存在: " + id));
                return;
            }
            if (a.validationId() == null || a.validationId().isBlank()) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "尚无校验报告"));
                return;
            }
            var report = reg.validationReport(a.validationId());
            if (report.isEmpty()) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "校验报告缺失"));
                return;
            }
            var out = new LinkedHashMap<String, Object>(report.get());
            out.put("ok", true);
            ctx.sendJson(200, out);
        }
    }

    public static final class Disable implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public Disable(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            JsonObject b;
            Integer v;
            try { b = body(ctx); v = resolveVersion(reg, id, versionOf(ctx, b)); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (v == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "因子不存在: " + id));
                return;
            }
            sendResult(ctx, reg.disable(id, v), 200);
        }
    }

    public static final class Retire implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public Retire(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            JsonObject b;
            Integer v;
            try { b = body(ctx); v = resolveVersion(reg, id, versionOf(ctx, b)); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (v == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "因子不存在: " + id));
                return;
            }
            sendResult(ctx, reg.retire(id, v), 200);
        }
    }

    public static final class DeleteDraft implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public DeleteDraft(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = DataUtils.pathVar(ctx, "id");
            JsonObject b;
            Integer v;
            try { b = body(ctx); v = resolveVersion(reg, id, versionOf(ctx, b)); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (v == null) {
                ctx.sendJson(404, Map.of("ok", false, "code", "NOT_FOUND", "error", "因子不存在: " + id));
                return;
            }
            sendResult(ctx, reg.delete(id, v), 200);
        }
    }

    // ── GC / purge ───────────────────────────────────────

    public static final class PurgePreview implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public PurgePreview(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            ctx.sendJson(200, reg.purge(true, "admin"));
        }
    }

    public static final class Purge implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public Purge(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            JsonObject b;
            try { b = body(ctx); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (b == null || !(b.get("dryRun") instanceof Boolean dryRun)) {
                ctx.sendJson(400, Map.of("ok", false, "error", "dryRun 必须为显式 boolean"));
                return;
            }
            String actor = b.getString("actor");
            ctx.sendJson(200, reg.purge(dryRun, actor == null ? "admin" : actor));
        }
    }

    public static final class Gc implements RouteHandler {
        private final FactorDslRegistry reg;
        private final AdminAuth auth;
        public Gc(@Inject FactorDslRegistry reg, @Inject AdminAuth auth) {
            this.reg = reg; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            JsonObject b;
            try { b = body(ctx); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("ok", false, "error", e.getMessage()));
                return;
            }
            if (b == null || !(b.get("dryRun") instanceof Boolean dryRun)) {
                ctx.sendJson(400, Map.of("ok", false, "error", "dryRun 必须为显式 boolean"));
                return;
            }
            String actor = b.getString("actor");
            ctx.sendJson(200, reg.gc(dryRun, actor == null ? "admin" : actor));
        }
    }
}
