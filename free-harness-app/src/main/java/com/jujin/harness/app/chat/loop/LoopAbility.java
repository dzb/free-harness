package com.jujin.harness.app.chat.loop;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolReply;
import com.jujin.harness.market.TimeUtils;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 会话 Loop 能力 — 创建/查看/修改/删除当前会话的后台定时任务。
 *
 * <p>任务只属于当前会话（sessionId 从运行绑定取）。三个写工具默认审批并标
 * {@code alwaysAsk} 硬闸（AUTO/记忆不可绕过），只读的 loop_list 才会自动放行。
 */
public final class LoopAbility implements Ability {

    private static final ZoneId CN = TimeUtils.CN_ZONE;
    private static final DateTimeFormatter CN_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final LoopService loops;

    @com.jujin.freeway.ioc.annotation.Inject
    public LoopAbility(LoopService loops) {
        this.loops = loops;
    }

    @Override public String id() { return "loop"; }
    @Override public String title() { return "会话 Loop"; }

    @Override
    public String whenToUse() {
        return "用户要在当前会话里定时/按间隔重复执行同一个任务（如每天盯盘、每 30 分钟看一次新闻）时使用；"
            + "支持间隔（分钟）与一次性指定时间，不支持 cron。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        String sid = run.get("sessionId", String.class);
        return List.of(createTool(sid), listTool(sid), updateTool(sid), deleteTool(sid));
    }

    private ToolDef createTool(String sid) {
        return ToolDef.builder("loop_create")
            .description("在当前会话创建后台定时任务：到点自动执行 prompt，结果作为该会话的一轮对话落历史。"
                + "至少提供 interval_minutes 或 run_at（二者都给：首次在 run_at，之后按间隔）。"
                + "interval 任务默认现在+interval 首次执行，run_now=true 立即执行。每会话最多 10 条。")
            .param("prompt", "每次后台执行的任务提示（<=4000 字符）")
            .param("interval_minutes", "integer", false, "重复间隔（分钟，1-10080）；不给则按一次性处理")
            .param("run_at", "string", false, "首次执行时间（CN，yyyy-MM-dd HH:mm）")
            .param("run_now", "boolean", false, "true = 立即到期执行一次")
            .alwaysAsk()
            .timeoutMs(5_000)
            .executor(args -> {
                if (sid == null) return ToolReply.error("缺少会话上下文，无法创建 loop 任务");
                String prompt = str(args.getString("prompt"));
                if (prompt == null) return ToolReply.error("prompt 不能为空");
                if (prompt.length() > LoopTask.MAX_PROMPT_CHARS) {
                    return ToolReply.error("prompt 不能超过 " + LoopTask.MAX_PROMPT_CHARS + " 字符");
                }
                Integer minutes = args.getInt("interval_minutes");
                if (minutes != null && (minutes < LoopTask.MIN_INTERVAL_MINUTES
                    || minutes > LoopTask.MAX_INTERVAL_MINUTES)) {
                    return ToolReply.error("interval_minutes 需在 1-10080 之间");
                }
                long runAt;
                try {
                    runAt = parseRunAt(args.getString("run_at"));
                } catch (IllegalArgumentException e) {
                    return ToolReply.error(e.getMessage());
                }
                if (minutes == null && runAt <= 0) {
                    return ToolReply.error("需要 interval_minutes 或 run_at（至少一个）");
                }
                boolean runNow = Boolean.TRUE.equals(args.getBoolean("run_now"));
                long now = loops.now();
                long intervalMs = minutes == null ? 0L : minutes * 60_000L;
                long next = runNow ? now : (runAt > 0 ? runAt : now + intervalMs);
                var task = new LoopTask("loop-" + shortId(), sid, prompt, intervalMs, next, true,
                    now, now, 0L, LoopTask.NEVER, "");
                var outcome = loops.create(task);
                if (!outcome.ok()) return ToolReply.error(outcome.error());
                return ToolReply.ok(JsonUtils.toJson(Map.of(
                    "message", "loop 任务已创建",
                    "task", describe(outcome.task()))));
            })
            .build();
    }

    private ToolDef listTool(String sid) {
        return ToolDef.builder("loop_list")
            .description("列出当前会话的全部 loop 任务（只读）：间隔/一次性、下次执行时间（CN）、"
                + "最近执行状态与错误。")
            .readOnly()
            .timeoutMs(5_000)
            .executor(args -> {
                if (sid == null) return ToolReply.ok("缺少会话上下文，没有可列的 loop 任务。");
                var tasks = loops.list(sid);
                var rows = tasks.stream().map(LoopAbility::describe).toList();
                return ToolReply.ok(JsonUtils.toJson(Map.of(
                    "count", rows.size(),
                    "tasks", rows)));
            })
            .build();
    }

    private ToolDef updateTool(String sid) {
        return ToolDef.builder("loop_update")
            .description("修改当前会话的 loop 任务：prompt / interval_minutes / enabled / run_now 至少一个。"
                + "改间隔或重新启用时下次执行从 now 重新计算；run_now=true 立即到期。")
            .param("task_id", "任务 id（来自 loop_list / loop_create）")
            .param("prompt", "string", false, "新的任务提示（<=4000 字符）")
            .param("interval_minutes", "integer", false, "新的重复间隔（1-10080）")
            .param("enabled", "boolean", false, "false=暂停（撤销调度），true=启用并从 now 重新计算")
            .param("run_now", "boolean", false, "true = 立即到期执行一次")
            .alwaysAsk()
            .timeoutMs(5_000)
            .executor(args -> {
                if (sid == null) return ToolReply.error("缺少会话上下文，无法更新 loop 任务");
                String taskId = str(args.getString("task_id"));
                if (taskId == null) return ToolReply.error("task_id 不能为空");
                String rawPrompt = args.getString("prompt");
                String prompt = str(rawPrompt);
                if (rawPrompt != null && prompt == null) return ToolReply.error("prompt 不能为空");
                if (prompt != null && prompt.length() > LoopTask.MAX_PROMPT_CHARS) {
                    return ToolReply.error("prompt 不能超过 " + LoopTask.MAX_PROMPT_CHARS + " 字符");
                }
                Integer minutes = args.getInt("interval_minutes");
                if (minutes != null && (minutes < LoopTask.MIN_INTERVAL_MINUTES
                    || minutes > LoopTask.MAX_INTERVAL_MINUTES)) {
                    return ToolReply.error("interval_minutes 需在 1-10080 之间");
                }
                Boolean enabled = args.getBoolean("enabled");
                boolean runNow = Boolean.TRUE.equals(args.getBoolean("run_now"));
                if (prompt == null && minutes == null && enabled == null && !runNow) {
                    return ToolReply.error("至少提供 prompt / interval_minutes / enabled / run_now 之一");
                }
                var patch = new LoopService.Patch(prompt, minutes == null ? null : minutes * 60_000L,
                    enabled, runNow);
                var outcome = loops.update(sid, taskId, patch);
                if (!outcome.ok()) return ToolReply.error(outcome.error());
                return ToolReply.ok(JsonUtils.toJson(Map.of(
                    "message", "loop 任务已更新",
                    "task", describe(outcome.task()))));
            })
            .build();
    }

    private ToolDef deleteTool(String sid) {
        return ToolDef.builder("loop_delete")
            .description("删除当前会话的 loop 任务（不可恢复）；正在执行的这一轮不会被中断，但不会再重排。")
            .param("task_id", "任务 id（来自 loop_list）")
            .alwaysAsk()
            .timeoutMs(5_000)
            .executor(args -> {
                if (sid == null) return ToolReply.error("缺少会话上下文，无法删除 loop 任务");
                String taskId = str(args.getString("task_id"));
                if (taskId == null) return ToolReply.error("task_id 不能为空");
                var outcome = loops.delete(sid, taskId);
                if (outcome.error() != null) return ToolReply.error(outcome.error());
                return ToolReply.ok(outcome.task() != null
                    ? "loop 任务已删除: " + taskId
                    : "任务不存在: " + taskId);
            })
            .build();
    }

    /** 展示形状：id/提示/间隔/一次性/启用/下次执行（epoch + CN）/最近状态。 */
    private static Map<String, Object> describe(LoopTask task) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", task.id());
        m.put("prompt", task.prompt());
        m.put("interval_minutes", task.intervalMs() / 60_000L);
        m.put("one_shot", task.oneShot());
        m.put("enabled", task.enabled());
        m.put("next_run_at", task.nextRunAt());
        m.put("next_run", cn(task.nextRunAt()));
        m.put("last_run_at", task.lastRunAt());
        m.put("last_run", task.lastRunAt() <= 0 ? "从未" : cn(task.lastRunAt()));
        m.put("last_status", task.lastStatus());
        m.put("last_error", task.lastError());
        return m;
    }

    private static String cn(long epochMs) {
        if (epochMs <= 0) return "无";
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), CN).format(CN_FORMAT);
    }

    /** 解析 run_at（CN）；空返回 0，格式错误抛 IllegalArgumentException。 */
    private static long parseRunAt(String raw) {
        String text = str(raw);
        if (text == null) return 0L;
        try {
            return LocalDateTime.parse(text, CN_FORMAT).atZone(CN).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("run_at 格式应为 yyyy-MM-dd HH:mm（CN 时区）");
        }
    }

    private static String str(String value) {
        if (value == null) return null;
        String s = value.strip();
        return s.isEmpty() ? null : s;
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
