package com.jujin.harness.data.tools;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.data.ability.AbilityRegistry.ToolFace;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具运行时 — Harness 的"守卫调度"职责：所有 LLM 工具调用经此一条路。
 *
 * <p>归一此前三种 dispatch 风格（ResearchManager if/else、WebToolsService switch、
 * MCP 闭包）：按名找 {@link ToolDef} → {@link PermissionEngine} 裁决 → 执行 →
 * {@link ToolLoopGuard} 记结果。守卫 HARD 判定抛 {@link AbortedException}
 * （非受检）——{@code LlmClientDefault.chatWithTools} 对它原样上抛，终止整轮
 * 工具循环；上层（ResearchManager 既有 catch）走失败路径，不落缓存。
 *
 * <p>与 {@link com.jujin.harness.data.tools.ToolLoopGuard} 的分工：Guard 管
 * "循环是否空转"，本类管"每一次调用是否被允许、是否执行成功"。
 * 权限裁决与循环计数都只在这里做一次——调用方不要再重复接守卫。
 */
public final class ToolRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(ToolRuntime.class);

    /** 守卫 HARD 判定 — 终止整轮工具循环（上层不得吞掉）。 */
    public static final class AbortedException extends RuntimeException {
        public AbortedException(String message) { super(message); }
    }

    private final PermissionEngine permissions;
    private final ToolLoopGuard loopGuard;
    /** 守卫 HARD 触发后的本进程闸 — 后续调用直接拒绝（reset 由新 agent run 调用）。 */
    private volatile boolean aborted;

    public ToolRuntime(PermissionEngine permissions, ToolLoopGuard loopGuard) {
        this.permissions = permissions;
        this.loopGuard = loopGuard;
    }

    /**
     * 分发一次工具调用。永远返回文本（结果直接进 LLM 上下文）；
     * 唯一例外是守卫 HARD → 抛 {@link AbortedException}。
     */
    public String dispatch(ToolFace face, String toolName, JsonObject args) {
        if (aborted) {
            return "工具循环已被守卫终止（先前触发死循环判定）— 请直接给出结论";
        }
        ToolDef def = face.tool(toolName);
        if (def == null) return "Unknown tool: " + toolName;

        Map<String, Object> argsMap = args != null ? args.toMap() : Map.of();
        var d = permissions.evaluate(toolName, argsMap, null);
        switch (d.decision()) {
            case DENY:
                LOG.info("Tool {} denied by rule [{}]: {}", toolName, d.ruleName(), d.reason());
                return "工具调用被拒绝（" + d.ruleName() + "）: " + d.reason();
            case ASK:
                // HITL 审批 UI 未接前，ASK 语义 = 待审批不可执行（不静默放行、不静默拒绝）
                return "工具调用待人工审批（" + d.ruleName() + "）: " + d.reason()
                    + " — 审批通过前无法执行，请改用其他数据源或直接给出结论";
            default:
                break;
        }

        long t0 = System.currentTimeMillis();
        String result;
        String errorCategory = null;
        try {
            result = def.execute(args);
        } catch (Exception e) {
            result = "Error: " + e.getMessage();
            errorCategory = "other";   // 认不出的类别不参与契约熔断（Guard 约定）
            LOG.debug("Tool {} failed: {}", toolName, e.getMessage());
        }

        if (loopGuard != null) {
            var verdict = loopGuard.onResult(new ToolLoopGuard.Call(
                toolName, String.valueOf(argsMap), result,
                System.currentTimeMillis(), !def.readOnly(), errorCategory));
            switch (verdict.kind()) {
                case HARD -> {
                    aborted = true;
                    LOG.warn("ToolLoopGuard HARD stop: {} — 后续工具调用全部拒绝", verdict.reason());
                    throw new AbortedException("工具循环守卫中止: " + verdict.reason());
                }
                case SUSPECTED -> {
                    // 疑似循环：不中断，把警告注入结果让 LLM 自纠（复核层是后续批次）
                    LOG.info("ToolLoopGuard suspected: {}", verdict.reason());
                    result = result + "\n\n⚠️ [循环守卫] " + verdict.reason()
                        + " — 若你在重复相同调用，请停止重试并改换策略或直接给出结论。";
                }
                default -> { }
            }
        }
        return result;
    }

    /** 新 agent 运行开始时重置守卫状态（守卫是进程级单例，状态不跨 run 串）。 */
    public void resetRun() {
        aborted = false;
        if (loopGuard != null) loopGuard.reset();
    }
}
