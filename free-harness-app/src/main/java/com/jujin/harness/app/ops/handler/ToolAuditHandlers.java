package com.jujin.harness.app.ops.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.audit.ToolAudit;
import com.jujin.harness.app.audit.ToolAuditFilter;
import com.jujin.harness.app.ops.AdminAuth;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 工具审计查询 API（D2c-2）：只读、严格鉴权、不暴露文件路径/原文。 */
public final class ToolAuditHandlers {

    private ToolAuditHandlers() {}

    /** GET /api/audit/tools?sessionId=&tool=&status=&since=&until=&limit= */
    public static final class QueryTools implements RouteHandler {
        private final ToolAudit audit;
        private final AdminAuth auth;

        public QueryTools(@Inject ToolAudit audit, @Inject AdminAuth auth) {
            this.audit = audit;
            this.auth = auth;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String sessionId = ctx.queryParam("sessionId").orElse(null);
            String tool = ctx.queryParam("tool").orElse(null);
            String status = ctx.queryParam("status").orElse(null);
            Long since = epoch(ctx.queryParam("since").orElse(null));
            Long until = epoch(ctx.queryParam("until").orElse(null));
            Integer limit = null;
            String rawLimit = ctx.queryParam("limit").orElse(null);
            if (rawLimit != null && !rawLimit.isBlank()) {
                try {
                    limit = Integer.parseInt(rawLimit.strip());
                } catch (NumberFormatException e) {
                    ctx.sendJson(400, Map.of("error", "limit 必须是整数"));
                    return;
                }
            }
            var items = audit.query(new ToolAuditFilter(sessionId, tool, status,
                since, until, limit));
            var m = new LinkedHashMap<String, Object>();
            m.put("count", items.size());
            m.put("items", items);
            ctx.sendJson(200, m);
        }

        /** 支持 epoch 毫秒或 ISO-8601；非法返回 null（视为不限）。 */
        private static Long epoch(String raw) {
            if (raw == null || raw.isBlank()) return null;
            String s = raw.strip();
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException ignored) {
                try {
                    return Instant.parse(s).toEpochMilli();
                } catch (RuntimeException e) {
                    return null;
                }
            }
        }
    }
}
