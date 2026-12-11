package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 目标达成验证器配置（随目标 JSON 的 {@code validation} 字段持久化）。
 *
 * <p>双层开关默认关闭：全局 {@code goal.validator.enabled=false} + 每目标
 * {@code enabled=false}。只允许 test/build 预设，不接受任意 shell 命令。
 */
public record GoalValidation(
    boolean enabled,
    Kind kind,
    String cwd,
    int timeoutSeconds,
    String lastStatus,
    String lastDetail,
    long lastCheckedAt,
    long lastDurationMs
) {

    public enum Kind {
        TEST, BUILD;

        public static Kind parse(String raw) {
            if (raw == null || raw.isBlank()) return TEST;
            return switch (raw.strip().toLowerCase(java.util.Locale.ROOT)) {
                case "test" -> TEST;
                case "build" -> BUILD;
                default -> null;
            };
        }

        public String wire() { return name().toLowerCase(java.util.Locale.ROOT); }
    }

    public static final int MIN_TIMEOUT_SECONDS = 30;
    public static final int MAX_TIMEOUT_SECONDS = 600;
    public static final int DEFAULT_TIMEOUT_SECONDS = 300;

    public static final String STATUS_SKIPPED = "skipped";
    public static final String STATUS_PASSED = "passed";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_TIMEOUT = "timeout";

    public GoalValidation {
        if (kind == null) kind = Kind.TEST;
        if (timeoutSeconds < MIN_TIMEOUT_SECONDS || timeoutSeconds > MAX_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("timeoutSeconds 需在 30-600 之间");
        }
        cwd = cwd == null || cwd.isBlank() ? "." : cwd.strip();
        lastStatus = lastStatus == null ? "" : lastStatus.strip();
        lastDetail = lastDetail == null ? "" : lastDetail;
        if (lastCheckedAt < 0 || lastDurationMs < 0) {
            throw new IllegalArgumentException("时间戳/耗时不能为负");
        }
    }

    public static GoalValidation disabled() {
        return new GoalValidation(false, Kind.TEST, ".", DEFAULT_TIMEOUT_SECONDS,
            "", "", 0L, 0L);
    }

    public GoalValidation withConfig(boolean enabled, Kind kind, String cwd, int timeoutSeconds) {
        return new GoalValidation(enabled, kind, cwd, timeoutSeconds,
            lastStatus, lastDetail, lastCheckedAt, lastDurationMs);
    }

    public GoalValidation withResult(String status, String detail, long checkedAt,
                                     long durationMs) {
        return new GoalValidation(enabled, kind, cwd, timeoutSeconds,
            status, detail, checkedAt, durationMs);
    }

    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("enabled", enabled);
        m.put("kind", kind.wire());
        m.put("cwd", cwd);
        m.put("timeoutSeconds", timeoutSeconds);
        m.put("lastStatus", lastStatus);
        m.put("lastDetail", lastDetail);
        m.put("lastCheckedAt", lastCheckedAt);
        m.put("lastDurationMs", lastDurationMs);
        return m;
    }

    /** 读侧容错：坏数据/非法字段一律回落 disabled（不猜测用户意图）。 */
    public static GoalValidation fromJson(JsonObject o) {
        if (o == null) return disabled();
        try {
            boolean enabled = Boolean.TRUE.equals(o.get("enabled"));
            Kind kind = Kind.parse(o.getString("kind"));
            if (kind == null) return disabled();
            String cwd = o.getString("cwd");
            int timeout = intOf(o.get("timeoutSeconds"), DEFAULT_TIMEOUT_SECONDS);
            long checked = longOf(o.get("lastCheckedAt"));
            long duration = longOf(o.get("lastDurationMs"));
            return new GoalValidation(enabled, kind, cwd, timeout,
                o.getString("lastStatus"), o.getString("lastDetail"), checked, duration);
        } catch (RuntimeException e) {
            return disabled();
        }
    }

    private static int intOf(Object v, int fallback) {
        return v instanceof Number n ? n.intValue() : fallback;
    }

    private static long longOf(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
