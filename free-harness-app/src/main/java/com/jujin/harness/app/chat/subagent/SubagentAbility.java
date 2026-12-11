package com.jujin.harness.app.chat.subagent;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolReply;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 子代理能力 — 同步 {@code task} + 异步 {@code task_start/task_wait/task_stop}。
 *
 * <p>四个工具都标记只读（子代理本身只读、不写父历史），父会话据此免审批；
 * 子代理内部另有 {@code ApprovalScope(READONLY)} 硬保险。任务结果统一返回
 * JSON {@code {taskId,status,answer,turns,tools,error}}；失败路径返回中文 ToolReply.error。
 */
public final class SubagentAbility implements Ability {

    /** 工具超时与子代理墙钟预算（docs/subagent.md：3 分钟）。 */
    public static final long TASK_TIMEOUT_MS = 200_000L;
    static final int MAX_PROMPT_CHARS = 4000;
    static final int DEFAULT_WAIT_SECONDS = 60;
    static final int MAX_WAIT_SECONDS = 200;

    private final SubagentRunner runner;
    private final SubagentTaskManager tasks;

    /** 兼容旧测试/嵌入：自建任务管理器。 */
    public SubagentAbility(SubagentRunner runner) {
        this(runner, new SubagentTaskManager(runner));
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public SubagentAbility(SubagentRunner runner, SubagentTaskManager tasks) {
        this.runner = runner;
        this.tasks = tasks;
    }

    @Override public String id() { return "subagent"; }
    @Override public String title() { return "只读子代理"; }

    @Override
    public String whenToUse() {
        return "任务可以拆成一段独立的只读研究（查行情/财报/公告/新闻、读历史诊断）且不需要写操作时，"
            + "用 task 同步委托；较长的研究可用 task_start 后台跑，task_wait 取结果、task_stop 取消。"
            + "子代理有自己的上下文与工具循环，不污染当前会话历史。";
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
                    var prompt = checkPrompt(args);
                    if (!prompt.ok()) return ToolReply.error(prompt.error());
                    if (sid == null || sid.isBlank()) {
                        return ToolReply.error("缺少会话上下文，无法委托子任务");
                    }
                    SubagentResult result;
                    try {
                        result = runner.run(prompt.text(), sid, account);
                    } catch (RuntimeException e) {
                        return ToolReply.error("子代理调用失败：" + messageOf(e));
                    }
                    if (result == null) return ToolReply.error("子代理没有返回结果");
                    if (!result.ok()) {
                        String reason = result.error().isBlank()
                            ? result.status().name() : result.error();
                        return ToolReply.error("子代理未完成（" + result.wireStatus() + "）：" + reason);
                    }
                    return ToolReply.ok(json(null, result.wireStatus(), result, null));
                })
                .build(),
            ToolDef.builder("task_start")
                .description("异步启动只读子代理任务，立即返回 taskId（status=queued）。"
                    + "之后用 task_wait 取结果、task_stop 取消；每会话最多 8 个、并发 2 个。")
                .param("prompt", "子代理任务/问题（必填，<=4000 字符）")
                .readOnly()
                .timeoutMs(5_000)
                .executor(args -> {
                    if (sid == null || sid.isBlank()) {
                        return ToolReply.error("缺少会话上下文，无法启动子代理任务");
                    }
                    var prompt = checkPrompt(args);
                    if (!prompt.ok()) return ToolReply.error(prompt.error());
                    var started = tasks.start(prompt.text(), sid, account);
                    if (!started.ok()) return ToolReply.error(started.error());
                    return ToolReply.ok(json(started.taskId(), started.status(), null, null));
                })
                .build(),
            ToolDef.builder("task_wait")
                .description("等待异步子代理任务的结果（默认 60 秒，最多 200 秒）。"
                    + "超时返回当前 status=running 且不取消任务；跨会话/不存在返回错误。")
                .param("task_id", "task_start 返回的任务 id")
                .param("timeout_seconds", "integer", false, "等待秒数（1-200，默认 60）")
                .readOnly()
                .timeoutMs(TASK_TIMEOUT_MS)
                .executor(args -> {
                    if (sid == null || sid.isBlank()) {
                        return ToolReply.error("缺少会话上下文，无法查询子代理任务");
                    }
                    String taskId = str(args.getString("task_id"));
                    if (taskId == null) return ToolReply.error("task_id 不能为空");
                    Integer raw = args.getInt("timeout_seconds");
                    long seconds = raw == null ? DEFAULT_WAIT_SECONDS
                        : Math.max(1, Math.min(MAX_WAIT_SECONDS, raw));
                    var r = tasks.wait(taskId, sid, seconds * 1000L);
                    if (r.error() != null) return ToolReply.error(r.error());
                    return ToolReply.ok(json(r.taskId(), r.status(), r.result(), null));
                })
                .build(),
            ToolDef.builder("task_stop")
                .description("停止异步子代理任务：排队中直接取消，执行中中断；终态任务原样返回（幂等）。")
                .param("task_id", "task_start 返回的任务 id")
                .readOnly()
                .timeoutMs(5_000)
                .executor(args -> {
                    if (sid == null || sid.isBlank()) {
                        return ToolReply.error("缺少会话上下文，无法停止子代理任务");
                    }
                    String taskId = str(args.getString("task_id"));
                    if (taskId == null) return ToolReply.error("task_id 不能为空");
                    var r = tasks.stop(taskId, sid);
                    if (r.error() != null) return ToolReply.error(r.error());
                    return ToolReply.ok(json(r.taskId(), r.status(), r.result(), null));
                })
                .build()
        );
    }

    /** 提示词校验结果（不用字符串 sentinel：合法 prompt 可以以 ! 开头）。 */
    private record PromptCheck(String text, String error) {
        boolean ok() { return error == null; }
    }

    private static PromptCheck checkPrompt(com.jujin.freeway.commons.json.JsonObject args) {
        String prompt = args.getString("prompt");
        if (prompt == null || prompt.isBlank()) {
            return new PromptCheck(null, "prompt 不能为空");
        }
        String clean = prompt.strip();
        if (clean.length() > MAX_PROMPT_CHARS) {
            return new PromptCheck(null, "prompt 不能超过 " + MAX_PROMPT_CHARS + " 字符");
        }
        return new PromptCheck(clean, null);
    }

    private static String json(String taskId, String status, SubagentResult result, String error) {
        var body = new LinkedHashMap<String, Object>();
        body.put("taskId", taskId == null ? "" : taskId);
        body.put("status", status == null ? "" : status);
        body.put("answer", result == null ? "" : result.answer());
        body.put("turns", result == null ? 0 : result.turns());
        body.put("tools", result == null ? List.of() : result.tools());
        body.put("error", error != null ? error : (result == null ? "" : result.error()));
        return JsonUtils.toJson(body);
    }

    private static String str(String value) {
        if (value == null) return null;
        String s = value.strip();
        return s.isEmpty() ? null : s;
    }

    private static String messageOf(Throwable t) {
        return t.getMessage() == null || t.getMessage().isBlank()
            ? t.getClass().getSimpleName() : t.getMessage();
    }
}
