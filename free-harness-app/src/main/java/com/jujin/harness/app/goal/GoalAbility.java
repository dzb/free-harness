package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolReply;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话目标能力 — 目标查看 / 建档 / 进度更新 / 清除 / 自动推进配置 / 达成验证器配置。
 *
 * <p>目标工具只写当前会话的 sessions/goals/{sessionId}.json（会话本地元数据），
 * 由本能力覆盖 {@link #autoAllow} 免去逐次审批；但 {@code goal_auto}（启动后台
 * 自动推进）与 {@code goal_validate}（配置达成验证器）例外：它们是写工具且带
 * {@code alwaysAsk} 硬闸，不能由 AUTO 静默放行。
 * 用户显式 DENY、只读模式与参数级规则仍然优先（权限层先裁决）。
 */
public final class GoalAbility implements Ability {

    private final GoalStore goals;
    /** 自动推进运行时；嵌入测试可为 null（只写策略、不登记调度）。 */
    private final GoalAutoService autoService;
    /** 达成验证服务；null = 未装配（测试降级为跳过验证）。 */
    private final com.jujin.harness.app.goal.validate.GoalValidationService validationService;

    /** 兼容旧构造（无自动调度/验证）；容器装配走三参构造。 */
    public GoalAbility(GoalStore goals) {
        this(goals, null, null);
    }

    public GoalAbility(GoalStore goals, GoalAutoService autoService) {
        this(goals, autoService, null);
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public GoalAbility(GoalStore goals, GoalAutoService autoService,
        com.jujin.harness.app.goal.validate.GoalValidationService validationService) {
        this.goals = goals;
        this.autoService = autoService;
        this.validationService = validationService;
    }

    @Override public String id() { return "goal"; }
    @Override public String title() { return "会话目标"; }

    @Override
    public String whenToUse() {
        return "用户提出长期/多步目标、需要跨轮持续跟踪，或查看/更新/清除当前会话目标时使用；"
            + "同一会话只有一个目标，完成或受阻要更新状态。";
    }

    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        // 只放行本能力的目标元数据工具；goal_auto（后台推进）与 goal_validate（改验证器）
        // 必须逐次审批，不能由 AUTO 静默放行。
        return readOnly || (toolName != null && toolName.startsWith("goal_")
            && !"goal_auto".equals(toolName) && !"goal_validate".equals(toolName));
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        String sid = run.get("sessionId", String.class);
        return List.of(
            ToolDef.builder("goal_get")
                .description("读取当前会话目标（目标、成功标准、状态、进度、下一步）与自动推进策略。"
                    + "没有目标时返回一句说明。")
                .readOnly()
                .executor(args -> {
                    if (sid == null) return ToolReply.error("缺少会话上下文，无法读取目标");
                    var goal = goals.get(sid);
                    if (goal == null) return ToolReply.ok("当前会话没有目标。");
                    var body = new LinkedHashMap<String, Object>();
                    body.put("goal", goal.toMap());
                    body.put("auto", goals.getAuto(sid).toMap());
                    body.put("validation", goals.getValidation(sid).toMap());
                    return ToolReply.ok(JsonUtils.toJson(body));
                })
                .build(),
            ToolDef.builder("goal_create")
                .description("为当前会话创建长期目标。已有目标时返回错误；先 goal_clear 再创建。"
                    + "用户明确说“设个目标/持续跟踪/分阶段完成”时才调用，不要每轮重复创建。")
                .param("objective", "目标一句话（可验证的结果，<=2000 字符）")
                .param("success_criteria", "成功标准/验收条件（可选）", false)
                .executor(args -> {
                    if (sid == null) return ToolReply.error("缺少会话上下文，无法创建目标");
                    String objective = args.getString("objective");
                    String criteria = args.getString("success_criteria");
                    var r = goals.create(sid, objective, criteria);
                    if (!r.ok()) return ToolReply.error(r.error());
                    return ToolReply.ok(JsonUtils.toJson(Map.of(
                        "message", "目标已创建",
                        "goal", r.goal().toMap())));
                })
                .build(),
            ToolDef.builder("goal_update")
                .description("更新当前会话目标的状态或进度。至少提供一个字段；"
                    + "status 可用 pursuing/paused/blocked/achieved/abandoned。"
                    + "每次推进后写 progress/next_step；达成或受阻时更新 status 并给 reason。"
                    + "置 achieved 前会按目标验证器跑 test/build 验证，失败时不改动目标并返回原因。")
                .param("status", "目标状态：pursuing/paused/blocked/achieved/abandoned", false)
                .param("progress", "当前进度摘要（空串清空）", false)
                .param("next_step", "下一步计划（空串清空）", false)
                .param("last_result", "最近一次结果/证据（空串清空）", false)
                .param("reason", "状态变更原因（达成/受阻时建议提供）", false)
                .timeoutMs(620_000)
                .executor(args -> {
                    if (sid == null) return ToolReply.error("缺少会话上下文，无法更新目标");
                    String statusRaw = args.getString("status");
                    GoalStatus status = null;
                    if (statusRaw != null && !statusRaw.isBlank()) {
                        status = GoalStatus.parse(statusRaw);
                        if (status == null) {
                            return ToolReply.error("未知目标状态：" + statusRaw
                                + "（可用 pursuing/paused/blocked/achieved/abandoned）");
                        }
                    }
                    var patch = new GoalStore.Patch(status, args.getString("progress"),
                        args.getString("next_step"), args.getString("last_result"),
                        args.getString("reason"));
                    if (patch.empty()) return ToolReply.error("没有要更新的字段");
                    Goal current = goals.get(sid);
                    if (current == null) {
                        return ToolReply.error("当前会话没有目标；请先创建目标");
                    }
                    if (status == GoalStatus.ACHIEVED && validationService != null
                            && current.status() == GoalStatus.PURSUING) {
                        var verified = validationService.verify(sid, current);
                        if (verified.run() && !verified.ok()) {
                            return ToolReply.error("目标达成验证未通过（" + verified.status()
                                + "）：" + verified.detail());
                        }
                    }
                    // CAS：验证可能耗时数分钟；期间 clear+recreate/并发修改一律 fail-closed。
                    var r = goals.update(sid, patch, current.id(), current.version());
                    if (!r.ok()) return ToolReply.error(r.error());
                    return ToolReply.ok(JsonUtils.toJson(Map.of(
                        "message", "目标已更新",
                        "goal", r.goal().toMap())));
                })
                .build(),
            ToolDef.builder("goal_validate")
                .description("配置当前会话目标的达成验证器（只跑 test/build 预设，不接受任意命令）。"
                    + "enabled 必填；kind=test|build；cwd 相对验证根；timeout_seconds 30-600。"
                    + "全局开关 goal.validator.enabled 关闭时不能开启。")
                .param("enabled", "boolean", true, "true=启用达成验证，false=关闭")
                .param("kind", "string", false, "验证类型：test 或 build（默认 test）")
                .param("cwd", "相对验证根的项目目录（默认 .）", false)
                .param("timeout_seconds", "integer", false, "超时秒数（30-600，默认 300）")
                .alwaysAsk()
                .timeoutMs(5_000)
                .executor(args -> {
                    if (sid == null) return ToolReply.error("缺少会话上下文，无法配置验证器");
                    Boolean enabled = args.getBoolean("enabled");
                    if (enabled == null) return ToolReply.error("enabled 必填（true/false）");
                    var current = goals.get(sid);
                    if (current == null) return ToolReply.error("当前会话没有目标；请先创建目标");
                    if (validationService == null) {
                        return ToolReply.error("验证服务未装配，无法配置");
                    }
                    if (enabled && !validationService.globalEnabled()) {
                        return ToolReply.error("验证器未全局启用（goal.validator.enabled=false）");
                    }
                    String kindRaw = args.getString("kind");
                    var kind = kindRaw == null || kindRaw.isBlank()
                        ? GoalValidation.Kind.TEST : GoalValidation.Kind.parse(kindRaw);
                    if (kind == null) return ToolReply.error("kind 只能是 test 或 build");
                    Integer timeout = args.getInt("timeout_seconds");
                    int seconds = timeout == null ? GoalValidation.DEFAULT_TIMEOUT_SECONDS : timeout;
                    if (seconds < GoalValidation.MIN_TIMEOUT_SECONDS
                        || seconds > GoalValidation.MAX_TIMEOUT_SECONDS) {
                        return ToolReply.error("timeout_seconds 需在 30-600 之间");
                    }
                    String cwd = args.getString("cwd");
                    if (cwd != null && !cwd.isBlank() && java.nio.file.Path.of(cwd).isAbsolute()) {
                        return ToolReply.error("cwd 必须是相对路径");
                    }
                    var written = goals.updateValidation(sid, v -> v.withConfig(
                        enabled, kind, cwd == null || cwd.isBlank() ? "." : cwd, seconds));
                    if (!written.ok()) return ToolReply.error(written.error());
                    var body = new LinkedHashMap<String, Object>();
                    body.put("message", enabled ? "已启用目标达成验证" : "已关闭目标达成验证");
                    body.put("validation", written.validation().toMap());
                    return ToolReply.ok(JsonUtils.toJson(body));
                })
                .build(),
            ToolDef.builder("goal_clear")
                .description("清除当前会话目标（任意状态）。用户明确要求结束/重设目标时调用。")
                .executor(args -> {
                    if (sid == null) return ToolReply.error("缺少会话上下文，无法清除目标");
                    boolean existed = goals.clear(sid);
                    return ToolReply.ok(existed ? "目标已清除。" : "当前会话没有目标。");
                })
                .build(),
            ToolDef.builder("goal_auto")
                .description("配置当前会话目标的自动推进（后台按间隔调用工具推进目标，仍受单飞/审批约束）。"
                    + "enabled 必填；interval_minutes(1-1440)、max_rounds(1-100)、"
                    + "max_duration_minutes(0-10080, 0=不限) 可选。预算/连续失败/连续无进展会自动停用"
                    + "并把目标置 blocked。开启前必须先有目标。")
                .param("enabled", "boolean", true, "true=开启自动推进，false=停止")
                .param("interval_minutes", "integer", false, "推进间隔分钟（1-1440，默认 5）")
                .param("max_rounds", "integer", false, "最多推进轮次（1-100，默认 10）")
                .param("max_duration_minutes", "integer", false,
                    "总时长预算分钟（0-10080，0=不限，默认 120）")
                .alwaysAsk()
                .timeoutMs(5_000)
                .executor(args -> {
                    if (sid == null) return ToolReply.error("缺少会话上下文，无法配置自动推进");
                    Boolean enabled = args.getBoolean("enabled");
                    if (enabled == null) {
                        return ToolReply.error("enabled 必填（true/false）");
                    }
                    Goal goal = goals.get(sid);
                    if (goal == null) {
                        return ToolReply.error("当前会话没有目标；请先创建目标");
                    }
                    if (enabled && !goal.active()) {
                        return ToolReply.error("目标不是 pursuing 状态（"
                            + goal.status().wire() + "），无法开启自动推进");
                    }
                    Integer intervalMin = args.getInt("interval_minutes");
                    if (intervalMin != null && (intervalMin < GoalAutoState.MIN_INTERVAL_MINUTES
                        || intervalMin > GoalAutoState.MAX_INTERVAL_MINUTES)) {
                        return ToolReply.error("interval_minutes 需在 1-1440 之间");
                    }
                    Integer maxRounds = args.getInt("max_rounds");
                    if (maxRounds != null && (maxRounds < GoalAutoState.MIN_MAX_ROUNDS
                        || maxRounds > GoalAutoState.MAX_MAX_ROUNDS)) {
                        return ToolReply.error("max_rounds 需在 1-100 之间");
                    }
                    Integer maxDuration = args.getInt("max_duration_minutes");
                    if (maxDuration != null && (maxDuration < 0
                        || maxDuration > GoalAutoState.MAX_DURATION_MINUTES)) {
                        return ToolReply.error("max_duration_minutes 需在 0-10080 之间（0=不限）");
                    }
                    GoalAutoState cur = goals.getAuto(sid);
                    long intervalMs = intervalMin != null
                        ? intervalMin * 60_000L : cur.intervalMs();
                    int roundsLimit = maxRounds != null ? maxRounds : cur.maxRounds();
                    long durationMs = maxDuration != null
                        ? maxDuration * 60_000L : cur.maxDurationMs();
                    long now = System.currentTimeMillis();
                    GoalAutoState next;
                    if (!enabled) {
                        next = cur.stopped(now);
                    } else if (cur.enabled()) {
                        next = cur.withPolicy(intervalMs, roundsLimit, durationMs, now);
                    } else {
                        var fresh = new GoalAutoState(false, intervalMs, roundsLimit, 0,
                            durationMs, 0, 0, 0, 0, 0, cur.maxConsecutiveErrors(), 0,
                            cur.maxStagnantRounds(), goal.version(),
                            GoalAutoState.STATUS_NEVER, "");
                        next = fresh.enabledNow(now, goal.version());
                    }
                    var written = goals.setAuto(sid, next);
                    if (!written.ok()) return ToolReply.error(written.error());
                    if (next.enabled() && autoService != null) {
                        autoService.schedule(sid);
                    }
                    var body = new LinkedHashMap<String, Object>();
                    body.put("message", enabled ? "已开启目标自动推进" : "已停止目标自动推进");
                    body.put("auto", next.toMap());
                    return ToolReply.ok(JsonUtils.toJson(body));
                })
                .build()
        );
    }
}
