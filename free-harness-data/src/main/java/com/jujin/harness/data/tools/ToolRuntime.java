package com.jujin.harness.data.tools;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.data.ability.Ability;
import com.jujin.harness.data.ability.AbilityRegistry.ToolFace;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具运行时 — Harness 的"守卫调度"职责：所有 LLM 工具调用经此一条路。
 *
 * <p>归一此前三种 dispatch 风格（ResearchManager if/else、WebToolsService switch、
 * MCP 闭包）：按名找 {@link ToolDef} → 审批裁决 → 执行（带预算）→
 * {@link ToolLoopGuard} 记结果。守卫 HARD 判定抛 {@link AbortedException}
 * （非受检）——{@code LlmClientDefault.chatWithTools} 对它原样上抛，终止整轮
 * 工具循环；上层（ResearchManager/chat 既有 catch）走失败路径。
 *
 * <p><b>审批策略单一真源</b>（cindy approval-policy）：一个工具是否免审由声明它的
 * {@link Ability#autoAllow} 决定（缺省只读放行、写副作用待审批），本类不做第二次
 * 发明；注入的 {@link PermissionEngine} 是用户规则层（显式 DENY/ASK 压过一切）。
 *
 * <p><b>守卫按线程隔离</b>：{@code ThreadLocal<ToolLoopGuard>} — 诊断各节点与 chat
 * 请求各在自己的虚拟线程上同步跑完工具循环，线程局部 = 天然按 run 隔离，并发 run
 * 互不污染（旧实现进程级单例会被并发 run 串状态）。
 */
public final class ToolRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(ToolRuntime.class);
    /** 未声明 timeoutMs 的工具的缺省预算（0 的工具完全交给底层客户端超时）。 */
    static final long DEFAULT_TIMEOUT_MS = 60_000;

    /** 守卫 HARD 判定 — 终止整轮工具循环（上层不得吞掉）。 */
    public static final class AbortedException extends RuntimeException {
        public AbortedException(String message) { super(message); }
    }

    private final PermissionEngine userRules;
    private final ThreadLocal<ToolLoopGuard> guard = ThreadLocal.withInitial(ToolLoopGuard::new);
    private final ThreadLocal<Boolean> aborted = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public ToolRuntime(PermissionEngine userRules) {
        this.userRules = userRules;
    }

    /**
     * 分发一次工具调用。永远返回文本（结果直接进 LLM 上下文）；
     * 唯一例外是守卫 HARD → 抛 {@link AbortedException}。
     */
    public String dispatch(ToolFace face, String toolName, JsonObject args) {
        if (aborted.get()) {
            return "工具循环已被守卫终止（先前触发死循环判定）— 请直接给出结论";
        }
        ToolDef def = face.tool(toolName);
        if (def == null) return "Unknown tool: " + toolName;

        Map<String, Object> argsMap = args != null ? args.toMap() : Map.of();

        // 1) 用户规则层（显式 DENY/ASK 压过 ability 缺省）
        var d = userRules.evaluate(toolName, argsMap, null);
        switch (d.decision()) {
            case DENY:
                LOG.info("Tool {} denied by user rule [{}]: {}", toolName, d.ruleName(), d.reason());
                return "工具调用被拒绝（" + d.ruleName() + "）: " + d.reason();
            case ASK:
                return "工具调用待人工审批（" + d.ruleName() + "）: " + d.reason()
                    + " — 审批通过前无法执行，请改用其他数据源或直接给出结论";
            default:
                break;
        }

        // 2) owner 审批（单一真源 = Ability.autoAllow；缺省只读放行、写待审批）
        Ability owner = face.ownerOf(toolName);
        boolean allowed = owner != null && owner.autoAllow(toolName, def.readOnly());
        if (!allowed) {
            LOG.info("Tool {} awaits approval (owner={}, readOnly={})",
                toolName, owner != null ? owner.id() : "?", def.readOnly());
            return "工具调用待人工审批（" + (owner != null ? owner.id() : "unknown") + "）"
                + " — 请改用其他数据源或直接给出结论";
        }

        // 3) 执行（带预算）+ 守卫记结果
        long t0 = System.currentTimeMillis();
        String result;
        String errorCategory = null;
        try {
            result = executeWithBudget(def, args);
        } catch (Exception e) {
            result = "Error: " + e.getMessage();
            errorCategory = "other";   // 认不出的类别不参与契约熔断（Guard 约定）
            LOG.debug("Tool {} failed: {}", toolName, e.getMessage());
        }

        var verdict = guard.get().onResult(new ToolLoopGuard.Call(
            toolName, String.valueOf(argsMap), result,
            System.currentTimeMillis(), !def.readOnly(), errorCategory));
        switch (verdict.kind()) {
            case HARD -> {
                aborted.set(Boolean.TRUE);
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
        return result;
    }

    /** 预算内执行 — 超时放弃等待并返回错误文本（虚拟线程继续跑完但结果被弃）。 */
    private String executeWithBudget(ToolDef def, JsonObject args) throws Exception {
        long budget = def.timeoutMs() > 0 ? def.timeoutMs() : DEFAULT_TIMEOUT_MS;
        var ref = new AtomicReference<String>();
        var worker = Thread.ofVirtual().name("tool-" + def.name()).start(() -> {
            try { ref.set(def.execute(args)); }
            catch (Exception e) { ref.set("Error: " + e.getMessage()); }
        });
        worker.join(budget);
        if (worker.isAlive()) {
            LOG.warn("Tool {} exceeded budget {}ms — abandoning worker", def.name(), budget);
            return "工具执行超时（" + budget + "ms）— 请改用其他数据源或稍后重试";
        }
        String r = ref.get();
        return r != null ? r : "Error: 工具无返回";
    }

    /** 新 agent 运行开始时重置当前线程的守卫状态（线程局部 = 按 run 隔离）。 */
    public void resetRun() {
        aborted.set(Boolean.FALSE);
        guard.get().reset();
    }
}
