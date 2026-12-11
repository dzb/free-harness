package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话目标的自动推进策略（随目标 JSON 的 {@code auto} 字段持久化，不可变）。
 *
 * <p>默认关闭（{@code enabled=false}）；用户/模型必须显式用 {@code goal_auto} 开启。
 * 预算与熔断：
 * <ul>
 *   <li>{@code maxRounds}（1–100，默认 10）：消耗轮次上限；</li>
 *   <li>{@code maxDurationMs}（0=不限，默认 2 小时）：从 {@code startedAt} 起的墙钟预算；</li>
 *   <li>{@code maxConsecutiveErrors}（默认 3）：连续失败熔断；</li>
 *   <li>{@code maxStagnantRounds}（默认 3）：{@code goal.version} 连续无变化熔断。</li>
 * </ul>
 */
public record GoalAutoState(
    boolean enabled,
    long intervalMs,
    int maxRounds,
    int roundsUsed,
    long maxDurationMs,
    long startedAt,
    long deadlineAt,
    long nextRunAt,
    long lastRunAt,
    int consecutiveErrors,
    int maxConsecutiveErrors,
    int stagnantRounds,
    int maxStagnantRounds,
    long lastGoalVersion,
    String lastStatus,
    String lastError
) {

    public static final long DEFAULT_INTERVAL_MS = 5 * 60_000L;
    public static final int DEFAULT_MAX_ROUNDS = 10;
    public static final long DEFAULT_MAX_DURATION_MS = 2 * 60 * 60_000L;
    public static final int DEFAULT_MAX_CONSECUTIVE_ERRORS = 3;
    public static final int DEFAULT_MAX_STAGNANT_ROUNDS = 3;

    public static final int MIN_INTERVAL_MINUTES = 1;
    public static final int MAX_INTERVAL_MINUTES = 1440;
    public static final int MIN_MAX_ROUNDS = 1;
    public static final int MAX_MAX_ROUNDS = 100;
    public static final int MAX_DURATION_MINUTES = 10080; // 0 = 不限

    public static final String STATUS_NEVER = "never";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_SUCCESS = "success";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_SKIPPED = "skipped";
    public static final String STATUS_WAITING = "waiting";
    public static final String STATUS_CANCELLED = "cancelled";
    public static final String STATUS_BUDGET_EXHAUSTED = "budget_exhausted";

    public GoalAutoState {
        if (intervalMs < MIN_INTERVAL_MINUTES * 60_000L
            || intervalMs > MAX_INTERVAL_MINUTES * 60_000L) {
            throw new IllegalArgumentException("intervalMs 需在 1-1440 分钟之间");
        }
        if (maxRounds < MIN_MAX_ROUNDS || maxRounds > MAX_MAX_ROUNDS) {
            throw new IllegalArgumentException("maxRounds 需在 1-100 之间");
        }
        if (maxDurationMs < 0 || maxDurationMs > MAX_DURATION_MINUTES * 60_000L) {
            throw new IllegalArgumentException("maxDurationMs 需在 0-10080 分钟之间（0=不限）");
        }
        if (roundsUsed < 0 || consecutiveErrors < 0 || stagnantRounds < 0
            || maxConsecutiveErrors < 1 || maxStagnantRounds < 1) {
            throw new IllegalArgumentException("轮次/计数不能为负，熔断阈值至少 1");
        }
        if (startedAt < 0 || deadlineAt < 0 || nextRunAt < 0 || lastRunAt < 0) {
            throw new IllegalArgumentException("时间戳不能为负");
        }
        if (lastGoalVersion < 0) throw new IllegalArgumentException("lastGoalVersion 不能为负");
        lastStatus = lastStatus == null || lastStatus.isBlank() ? STATUS_NEVER : lastStatus.strip();
        lastError = lastError == null ? "" : lastError;
    }

    /** 默认关闭状态（首次 / 无 auto 字段）。 */
    public static GoalAutoState disabled() {
        return new GoalAutoState(false, DEFAULT_INTERVAL_MS, DEFAULT_MAX_ROUNDS, 0,
            DEFAULT_MAX_DURATION_MS, 0, 0, 0, 0, 0, DEFAULT_MAX_CONSECUTIVE_ERRORS, 0,
            DEFAULT_MAX_STAGNANT_ROUNDS, 0, STATUS_NEVER, "");
    }

    /** 以当前策略开启：重置预算与计数器，首轮立即到期。 */
    public GoalAutoState enabledNow(long now, long goalVersion) {
        long deadline = maxDurationMs > 0 ? now + maxDurationMs : 0;
        return new GoalAutoState(true, intervalMs, maxRounds, 0, maxDurationMs,
            now, deadline, now, 0, 0, maxConsecutiveErrors, 0, maxStagnantRounds,
            goalVersion, STATUS_NEVER, "");
    }

    /** 关闭自动（保留计数与历史，仅清 nextRunAt）。 */
    public GoalAutoState stopped(long now) {
        return new GoalAutoState(false, intervalMs, maxRounds, roundsUsed, maxDurationMs,
            startedAt, deadlineAt, 0, lastRunAt, consecutiveErrors, maxConsecutiveErrors,
            stagnantRounds, maxStagnantRounds, lastGoalVersion, lastStatus, lastError);
    }

    /** 改策略但保持启用状态与计数（已启用时调整参数）。 */
    public GoalAutoState withPolicy(long newIntervalMs, int newMaxRounds, long newMaxDurationMs,
                                    long now) {
        long deadline = newMaxDurationMs > 0
            ? (startedAt > 0 ? startedAt + newMaxDurationMs : now + newMaxDurationMs)
            : 0;
        return new GoalAutoState(enabled, newIntervalMs, newMaxRounds, roundsUsed,
            newMaxDurationMs, startedAt, deadline, nextRunAt, lastRunAt, consecutiveErrors,
            maxConsecutiveErrors, stagnantRounds, maxStagnantRounds, lastGoalVersion,
            lastStatus, lastError);
    }

    /** 墙钟预算是否已耗尽。 */
    public boolean durationExhausted(long now) {
        return deadlineAt > 0 && now >= deadlineAt;
    }

    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("enabled", enabled);
        m.put("intervalMs", intervalMs);
        m.put("maxRounds", maxRounds);
        m.put("roundsUsed", roundsUsed);
        m.put("maxDurationMs", maxDurationMs);
        m.put("startedAt", startedAt);
        m.put("deadlineAt", deadlineAt);
        m.put("nextRunAt", nextRunAt);
        m.put("lastRunAt", lastRunAt);
        m.put("consecutiveErrors", consecutiveErrors);
        m.put("maxConsecutiveErrors", maxConsecutiveErrors);
        m.put("stagnantRounds", stagnantRounds);
        m.put("maxStagnantRounds", maxStagnantRounds);
        m.put("lastGoalVersion", lastGoalVersion);
        m.put("lastStatus", lastStatus);
        m.put("lastError", lastError);
        return m;
    }

    public String toJson() {
        return JsonUtils.toJson(toMap());
    }

    /** 解析；缺失/非法返回 null（调用方回落到 {@link #disabled()}）。 */
    public static GoalAutoState fromJson(JsonObject o) {
        if (o == null) return null;
        try {
            return new GoalAutoState(
                bool(o.get("enabled"), false),
                longValue(o.getLong("intervalMs"), DEFAULT_INTERVAL_MS),
                intValue(o.getInt("maxRounds"), DEFAULT_MAX_ROUNDS),
                intValue(o.getInt("roundsUsed"), 0),
                longValue(o.getLong("maxDurationMs"), DEFAULT_MAX_DURATION_MS),
                longValue(o.getLong("startedAt"), 0L),
                longValue(o.getLong("deadlineAt"), 0L),
                longValue(o.getLong("nextRunAt"), 0L),
                longValue(o.getLong("lastRunAt"), 0L),
                intValue(o.getInt("consecutiveErrors"), 0),
                intValue(o.getInt("maxConsecutiveErrors"), DEFAULT_MAX_CONSECUTIVE_ERRORS),
                intValue(o.getInt("stagnantRounds"), 0),
                intValue(o.getInt("maxStagnantRounds"), DEFAULT_MAX_STAGNANT_ROUNDS),
                longValue(o.getLong("lastGoalVersion"), 0L),
                o.getString("lastStatus"),
                o.getString("lastError"));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long longValue(Long v, long fallback) { return v == null ? fallback : v; }

    private static int intValue(Integer v, int fallback) { return v == null ? fallback : v; }

    private static boolean bool(Object v, boolean fallback) {
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s.strip());
        return fallback;
    }
}
