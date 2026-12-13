package com.jujin.harness.app.audit;

/** 工具审计查询条件（sessionId/tool/status 为 null/空 = 不限；since/until 毫秒）。 */
public record ToolAuditFilter(String sessionId, String tool, String status,
                              Long since, Long until, Integer limit) {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    public int effectiveLimit() {
        int n = limit == null ? DEFAULT_LIMIT : limit;
        return Math.max(1, Math.min(MAX_LIMIT, n));
    }
}
