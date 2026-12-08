package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话目标（单会话单槽，不可变值对象）。
 *
 * <p>v1 语义：目标是**会话主线**，不自动起后台轮次；每次用户消息都会在 system
 * 尾部注入当前目标，模型用 {@code goal_update} 维护进度/下一步/状态。
 * 自动调度（预算、轮次、验证器）留给后续层。
 */
public record Goal(
    String id,
    String sessionId,
    String objective,
    String successCriteria,
    GoalStatus status,
    String progress,
    String nextStep,
    String lastResult,
    String statusReason,
    long createdAt,
    long updatedAt,
    long version
) {

    private static final int PROMPT_FIELD_CHARS = 600;

    public Goal {
        objective = trim(objective, 2000);
        successCriteria = trim(successCriteria, 2000);
        progress = trim(progress, 2000);
        nextStep = trim(nextStep, 2000);
        lastResult = trim(lastResult, 2000);
        statusReason = trim(statusReason, 1000);
        if (status == null) status = GoalStatus.PURSUING;
    }

    public boolean active() {
        return status == GoalStatus.PURSUING;
    }

    public boolean terminal() {
        return status.isTerminal();
    }

    /** 注入 system 尾部的目标段（内容有上限，避免把整段进度塞进 prompt）。 */
    public String renderPrompt() {
        var sb = new StringBuilder("## 当前会话目标\n");
        sb.append("目标：").append(clip(objective, PROMPT_FIELD_CHARS)).append('\n');
        sb.append("状态：").append(status.wire());
        if (status == GoalStatus.PURSUING) {
            sb.append("（推进中）");
        } else if (status.isResumable()) {
            sb.append("（可恢复）");
        } else {
            sb.append("（终态，只能清除）");
        }
        sb.append('\n');
        if (!successCriteria.isBlank()) {
            sb.append("成功标准：").append(clip(successCriteria, PROMPT_FIELD_CHARS)).append('\n');
        }
        if (!progress.isBlank()) {
            sb.append("当前进度：").append(clip(progress, PROMPT_FIELD_CHARS)).append('\n');
        }
        if (!nextStep.isBlank()) {
            sb.append("下一步：").append(clip(nextStep, PROMPT_FIELD_CHARS)).append('\n');
        }
        if (!lastResult.isBlank()) {
            sb.append("最近结果：").append(clip(lastResult, PROMPT_FIELD_CHARS)).append('\n');
        }
        if (!statusReason.isBlank()) {
            sb.append("状态说明：").append(clip(statusReason, PROMPT_FIELD_CHARS)).append('\n');
        }
        if (status == GoalStatus.PURSUING) {
            sb.append("推进要求：先检查当前目标与进度；能推进就推进，不能推进就说明阻塞并更新 ")
                .append("next_step/progress；达成后把 status 置为 achieved，不要空喊完成。\n");
        }
        return sb.toString();
    }

    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("sessionId", sessionId);
        m.put("objective", objective);
        m.put("successCriteria", successCriteria);
        m.put("status", status.wire());
        m.put("progress", progress);
        m.put("nextStep", nextStep);
        m.put("lastResult", lastResult);
        m.put("statusReason", statusReason);
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);
        m.put("version", version);
        return m;
    }

    public String toJson() {
        return JsonUtils.toJson(toMap());
    }

    static Goal from(JsonObject o, String fallbackSessionId) {
        if (o == null) return null;
        String sid = o.getString("sessionId");
        if (sid == null || sid.isBlank()) sid = fallbackSessionId;
        GoalStatus st = GoalStatus.parse(o.getString("status"));
        return new Goal(
            o.getString("id"),
            sid,
            o.getString("objective"),
            o.getString("successCriteria"),
            st == null ? GoalStatus.PURSUING : st,
            o.getString("progress"),
            o.getString("nextStep"),
            o.getString("lastResult"),
            o.getString("statusReason"),
            longValue(o.getLong("createdAt")),
            longValue(o.getLong("updatedAt")),
            longValue(o.getLong("version")));
    }

    private static long longValue(Long v) { return v == null ? 0L : v; }

    private static String trim(String s, int max) {
        if (s == null) return "";
        String v = s.strip();
        return v.length() > max ? v.substring(0, max) : v;
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String v = s.strip();
        return v.length() > max ? v.substring(0, max) + "…" : v;
    }
}
