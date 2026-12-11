package com.jujin.harness.app.chat.loop;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 一条会话 Loop（不可变）：到点后由后台调用 ChatAgent 执行 {@link #prompt}。
 *
 * <p>{@code intervalMs == 0} 表示一次性；执行后置 {@code enabled=false}。
 * {@code nextRunAt == 0} 表示没有下次。{@code lastStatus} 取值为
 * {@code never/running/success/failed/skipped/waiting/cancelled}。
 */
public record LoopTask(
    String id,
    String sessionId,
    String prompt,
    long intervalMs,
    long nextRunAt,
    boolean enabled,
    long createdAt,
    long updatedAt,
    long lastRunAt,
    String lastStatus,
    String lastError
) {

    public static final String NEVER = "never";
    public static final String RUNNING = "running";
    public static final String SUCCESS = "success";
    public static final String FAILED = "failed";
    public static final String SKIPPED = "skipped";
    public static final String WAITING = "waiting";
    public static final String CANCELLED = "cancelled";

    private static final Set<String> STATUSES =
        Set.of(NEVER, RUNNING, SUCCESS, FAILED, SKIPPED, WAITING, CANCELLED);

    public static final int MAX_PROMPT_CHARS = 4000;
    public static final int MIN_INTERVAL_MINUTES = 1;
    public static final int MAX_INTERVAL_MINUTES = 10080;

    public LoopTask {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id is required");
        if (sessionId == null || sessionId.isBlank())
            throw new IllegalArgumentException("sessionId is required");
        if (prompt == null || prompt.isBlank())
            throw new IllegalArgumentException("prompt is required");
        if (prompt.strip().length() > MAX_PROMPT_CHARS)
            throw new IllegalArgumentException("prompt 不能超过 " + MAX_PROMPT_CHARS + " 字符");
        if (intervalMs < 0) throw new IllegalArgumentException("intervalMs must be >= 0");
        if (nextRunAt < 0) throw new IllegalArgumentException("nextRunAt must be >= 0");
        if (createdAt < 0 || updatedAt < 0 || lastRunAt < 0)
            throw new IllegalArgumentException("timestamps must be >= 0");
        lastStatus = lastStatus == null || lastStatus.isBlank() ? NEVER : lastStatus.strip();
        if (!STATUSES.contains(lastStatus))
            throw new IllegalArgumentException("unknown lastStatus: " + lastStatus);
        lastError = lastError == null ? "" : lastError;
    }

    /** 一次性任务（没有 interval）。 */
    public boolean oneShot() {
        return intervalMs == 0;
    }

    /** 改 prompt（不动调度）。 */
    public LoopTask withPrompt(String newPrompt, long now) {
        return new LoopTask(id, sessionId, newPrompt, intervalMs, nextRunAt, enabled,
            createdAt, now, lastRunAt, lastStatus, lastError);
    }

    /** 改调度字段（enabled/interval/nextRunAt）。 */
    public LoopTask withSchedule(long newIntervalMs, long newNextRunAt, boolean newEnabled, long now) {
        return new LoopTask(id, sessionId, prompt, newIntervalMs, newNextRunAt, newEnabled,
            createdAt, now, lastRunAt, lastStatus, lastError);
    }

    /** 记录一次执行结果。 */
    public LoopTask withRun(long ranAt, String status, String error,
                            long newNextRunAt, boolean newEnabled, long now) {
        return new LoopTask(id, sessionId, prompt, intervalMs, newNextRunAt, newEnabled,
            createdAt, now, ranAt, status, error);
    }

    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("sessionId", sessionId);
        m.put("prompt", prompt);
        m.put("intervalMs", intervalMs);
        m.put("nextRunAt", nextRunAt);
        m.put("enabled", enabled);
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);
        m.put("lastRunAt", lastRunAt);
        m.put("lastStatus", lastStatus);
        m.put("lastError", lastError);
        return m;
    }

    public String toJson() {
        return JsonUtils.toJson(toMap());
    }

    public static LoopTask fromJson(JsonObject o) {
        if (o == null) return null;
        return new LoopTask(
            o.getString("id"),
            o.getString("sessionId"),
            o.getString("prompt"),
            asLong(o.get("intervalMs"), 0L),
            asLong(o.get("nextRunAt"), 0L),
            asBool(o.get("enabled"), true),
            asLong(o.get("createdAt"), 0L),
            asLong(o.get("updatedAt"), 0L),
            asLong(o.get("lastRunAt"), 0L),
            o.getString("lastStatus"),
            o.getString("lastError"));
    }

    private static long asLong(Object v, long fallback) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.strip());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean asBool(Object v, boolean fallback) {
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s.strip());
        return fallback;
    }
}
