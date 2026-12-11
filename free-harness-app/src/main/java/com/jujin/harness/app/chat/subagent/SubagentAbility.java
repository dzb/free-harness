package com.jujin.harness.app.chat.subagent;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolReply;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 子代理能力 — 工具 {@code task}：把一段独立的只读研究同步委托给子代理。
 *
 * <p>{@code task} 标记只读（子代理本身只读、不写父历史），父会话据此免审批；
 * 子代理内部另有 {@code ApprovalScope(READONLY)} 硬保险。返回
 * {@code {status, answer, turns, tools}} 或一句中文错误。
 */
public final class SubagentAbility implements Ability {

    /** 工具超时与子代理墙钟预算（docs/subagent.md：3 分钟）。 */
    public static final long TASK_TIMEOUT_MS = 200_000L;
    static final int MAX_PROMPT_CHARS = 4000;

    private final SubagentRunner runner;

    @com.jujin.freeway.ioc.annotation.Inject
    public SubagentAbility(SubagentRunner runner) {
        this.runner = runner;
    }

    @Override public String id() { return "subagent"; }
    @Override public String title() { return "只读子代理"; }

    @Override
    public String whenToUse() {
        return "任务可以拆成一段独立的只读研究（查行情/财报/公告/新闻、读历史诊断）且不需要写操作时，"
            + "用 task 委托给子代理：它有自己的上下文与工具循环，不污染当前会话历史。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        String sid = run.get("sessionId", String.class);
        String account = run.get("account", String.class);
        return List.of(
            ToolDef.builder("task")
                .description("把一段独立的只读研究委托给子代理（独立上下文、只读工具面，不写当前会话历史）。"
                    + "prompt 写清任务、标的与期望产出；子代理返回结论与所用工具。"
                    + "需要写操作/审批的动作不要交给子代理。")
                .param("prompt", "委托给子代理的任务/问题（必填，<=4000 字符）")
                .readOnly()
                .timeoutMs(TASK_TIMEOUT_MS)
                .executor(args -> {
                    if (sid == null || sid.isBlank()) {
                        return ToolReply.error("缺少会话上下文，无法委托子任务");
                    }
                    String prompt = args.getString("prompt");
                    if (prompt == null || prompt.isBlank()) {
                        return ToolReply.error("prompt 不能为空");
                    }
                    String clean = prompt.strip();
                    if (clean.length() > MAX_PROMPT_CHARS) {
                        return ToolReply.error("prompt 不能超过 " + MAX_PROMPT_CHARS + " 字符");
                    }
                    SubagentResult result;
                    try {
                        result = runner.run(clean, sid, account);
                    } catch (RuntimeException e) {
                        return ToolReply.error("子代理调用失败："
                            + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                    }
                    if (result == null) return ToolReply.error("子代理没有返回结果");
                    if (!result.ok()) {
                        String reason = result.error().isBlank() ? result.status().name() : result.error();
                        return ToolReply.error("子代理未完成（" + result.wireStatus() + "）：" + reason);
                    }
                    var body = new LinkedHashMap<String, Object>();
                    body.put("status", result.wireStatus());
                    body.put("answer", result.answer());
                    body.put("turns", result.turns());
                    body.put("tools", result.tools());
                    return ToolReply.ok(JsonUtils.toJson(body));
                })
                .build()
        );
    }
}
