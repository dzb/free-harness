package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolReply;
import java.util.List;
import java.util.Map;

/**
 * 会话目标能力 — 目标查看 / 建档 / 进度更新 / 清除。
 *
 * <p>目标工具只写当前会话的 sessions/goals/{sessionId}.json（会话本地元数据），
 * 由本能力覆盖 {@link #autoAllow} 免去逐次审批；用户显式 DENY、只读模式与
 * 参数级规则仍然优先（权限层先裁决）。
 */
public final class GoalAbility implements Ability {

    private final GoalStore goals;

    @com.jujin.freeway.ioc.annotation.Inject
    public GoalAbility(GoalStore goals) {
        this.goals = goals;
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
        // 只放行本能力的目标元数据工具；READONLY 模式与用户 DENY 在 ToolRuntime 先行裁决。
        return readOnly || (toolName != null && toolName.startsWith("goal_"));
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        String sid = run.get("sessionId", String.class);
        return List.of(
            ToolDef.builder("goal_get")
                .description("读取当前会话目标（目标、成功标准、状态、进度、下一步）。没有目标时返回一句说明。")
                .readOnly()
                .executor(args -> {
                    if (sid == null) return ToolReply.error("缺少会话上下文，无法读取目标");
                    var goal = goals.get(sid);
                    return ToolReply.ok(goal == null ? "当前会话没有目标。" : goal.toJson());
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
                    + "每次推进后写 progress/next_step；达成或受阻时更新 status 并给 reason。")
                .param("status", "目标状态：pursuing/paused/blocked/achieved/abandoned", false)
                .param("progress", "当前进度摘要（空串清空）", false)
                .param("next_step", "下一步计划（空串清空）", false)
                .param("last_result", "最近一次结果/证据（空串清空）", false)
                .param("reason", "状态变更原因（达成/受阻时建议提供）", false)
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
                    var r = goals.update(sid, patch);
                    if (!r.ok()) return ToolReply.error(r.error());
                    return ToolReply.ok(JsonUtils.toJson(Map.of(
                        "message", "目标已更新",
                        "goal", r.goal().toMap())));
                })
                .build(),
            ToolDef.builder("goal_clear")
                .description("清除当前会话目标（任意状态）。用户明确要求结束/重设目标时调用。")
                .executor(args -> {
                    if (sid == null) return ToolReply.error("缺少会话上下文，无法清除目标");
                    boolean existed = goals.clear(sid);
                    return ToolReply.ok(existed ? "目标已清除。" : "当前会话没有目标。");
                })
                .build()
        );
    }
}
