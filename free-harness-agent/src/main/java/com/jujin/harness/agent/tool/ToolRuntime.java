package com.jujin.harness.agent.tool;

import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.approval.ApprovalScope;
import com.jujin.harness.agent.util.CanonicalJson;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具运行时 — Harness 的"守卫调度"职责：所有 LLM 工具调用经此一条路。
 *
 * <p>归一此前三种 dispatch 风格（ResearchManager if/else、WebToolsService switch、
 * MCP 闭包）：按名找 {@link ToolDef} → 审批裁决 → 执行（带预算）→
 * {@link ToolLoopGuard} 记结果。守卫 HARD 判定抛 {@link AbortedException}
 * （非受检）——{@code HttpLlmClient.chatWithTools} 对它原样上抛，终止整轮
 * 工具循环；上层（ResearchManager/chat 既有 catch）走失败路径。
 *
 * <p><b>审批策略单一真源</b>（cindy approval-policy）：一个工具是否免审由声明它的
 * {@link Ability#autoAllow} 决定（缺省只读放行、写副作用待审批），本类不做第二次
 * 发明；注入的 {@link PermissionEngine} 是用户规则层（显式 DENY/ASK 压过一切）。
 *
 * <p><b>守卫按 run 隔离</b>：每个工具循环用 {@link #beginRun()} 取得自有
 * {@code RunState}（guard + abort latch + abandoned workers）；worker/嵌套 MCP 调用继承
 * 同一状态。关闭 scope 只中断本 run 的 abandoned worker，并发 run 互不污染。旧实现的
 * 手动 {@code resetRun()} / 全局 static ABANDONED 已删除（审计 P1：KD-02）。
 */
public final class ToolRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(ToolRuntime.class);
    /** 未声明 timeoutMs 的工具的缺省预算（0 的工具完全交给底层客户端超时）。 */
    static final long DEFAULT_TIMEOUT_MS = 60_000;

    /** 守卫 HARD 判定 — 终止整轮工具循环（上层不得吞掉）。 */
    public static final class AbortedException extends RuntimeException {
        public AbortedException(String message) { super(message); }
    }

    /** 用户/程序停止 — 工具预算等待被中断；上层映射为 CANCELLED。 */
    public static final class CancelledException extends RuntimeException {
        public CancelledException(String message) { super(message); }
    }

    /**
     * 一次工具分发的原始产物 — 供自由循环执行器（AgentRunner/复核层）消费 verdict。
     * {@code output} 为未装饰的原始结果（SUSPECTED 警告注入是 legacy dispatch 的行为，
     * 不在此处）。
     */
    public record DispatchResult(String output, ToolLoopGuard.Verdict verdict, ToolReply reply) {}

    /**
     * 审批预检结果 — 只判定、不执行、不写守卫。
     *
     * <p>{@code def == null} 表示未知工具（调用方按普通执行路径拿到 "Unknown tool"，
     * 不应当把它当成需要审批的调用）。
     */
    public record Preflight(PermissionEngine.Decision decision, String reason, String ruleName,
                            ToolDef def, Ability owner) {
        public boolean known() { return def != null; }
    }

    /** 审批挂起 — 调用方声明 suspendOnAsk 时抛出（chat 有会话可恢复；诊断循环不可挂起走文本）。 */
    public static final class PendingApprovalException extends RuntimeException {
        public final String toolName;
        public final JsonObject args;
        public final String reason;
        public final boolean readOnly;
        public final boolean alwaysAsk;
        public PendingApprovalException(String toolName, JsonObject args, String reason) {
            this(toolName, args, reason, false, false);
        }
        public PendingApprovalException(String toolName, JsonObject args, String reason,
                                        boolean readOnly, boolean alwaysAsk) {
            super(reason);
            this.toolName = toolName;
            this.args = args;
            this.reason = reason;
            this.readOnly = readOnly;
            this.alwaysAsk = alwaysAsk;
        }
    }

    /** 合法长轮询工具：重复调用是业务语义，不参与死循环判定。 */
    private static final Set<String> POLLING_TOOLS = Set.of(
        "get_job_status", "get_batch_status", "get_backtest_job", "get_latest_diagnosis",
        "get_diagnosis_progress", "factor_run_status", "task_wait");

    private final PermissionEngine userRules;

    /**
     * One logical tool loop's mutable state. Guard + abort latch + abandoned
     * workers used to be thread-local/static and reset by every caller. They now
     * belong to an explicit RunScope: concurrent runs are isolated and closing
     * one run interrupts only its own abandoned workers.
     */
    private static final class RunState {
        final ToolLoopGuard guard;
        final java.util.concurrent.atomic.AtomicBoolean aborted =
            new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.Set<Thread> abandonedWorkers = java.util.Collections
            .synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));
        final java.util.concurrent.atomic.AtomicInteger abandonedCount =
            new java.util.concurrent.atomic.AtomicInteger();

        RunState() {
            guard = new ToolLoopGuard();
            guard.excludeTools(POLLING_TOOLS.toArray(String[]::new));
        }

        void close() {
            for (Thread t : abandonedWorkers.toArray(new Thread[0])) {
                if (t.isAlive()) t.interrupt();
                abandonedWorkers.remove(t);
            }
            abandonedCount.set(0);
        }
    }

    /**
     * Explicit ownership of one tool loop. Callers wrap an AgentRunner run (or a
     * single standalone dispatch like /api/tools/invoke) in try-with-resources.
     * Nested worker threads inherit the same state, so loop guards and nested
     * MCP dispatch remain inside the same run.
     */
    public final class RunScope implements AutoCloseable {
        private final RunState previous;
        private final RunState state;
        private boolean closed;

        private RunScope(RunState previous, RunState state) {
            this.previous = previous;
            this.state = state;
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            state.close();
            if (previous == null) runState.remove();
            else runState.set(previous);
        }
    }

    /**
     * Bounded context for adapter proxies (e.g. >100-MCP tools): an inner call runs
     * through the same ToolRuntime/preflight/guard/audit as a direct call. Only the
     * approval scope + whether the outer call was explicitly user-approved is needed.
     */
    private record InvocationContext(ApprovalScope scope, boolean callerApproved,
                                     Map<String, ApprovalDecision> nestedApprovals,
                                     boolean nestedSuspend) {
        InvocationContext {
            nestedApprovals = nestedApprovals == null ? Map.of() : Map.copyOf(nestedApprovals);
        }
    }
    private final ThreadLocal<InvocationContext> invocationContext = new ThreadLocal<>();
    private static final int ABANDONED_MAX = 32;
    private final ThreadLocal<RunState> runState = new ThreadLocal<>();
    private final java.util.concurrent.atomic.LongAdder acquiredCount =
        new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder busyCount =
        new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder abandonedTotal =
        new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.AtomicInteger activePermits =
        new java.util.concurrent.atomic.AtomicInteger();

    /** 资源预算：tool → 全局信号量；session → tool → 会话信号量。 */
    private final Map<String, java.util.concurrent.Semaphore> globalByTool =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Map<String, java.util.concurrent.Semaphore>> sessionByTool =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final ThreadLocal<String> sessionId = new ThreadLocal<>();
    private final long resourceWaitMs;
    private volatile ToolAuditSink auditSink = ToolAuditSink.NOOP;

    public ToolRuntime(PermissionEngine userRules) {
        this(userRules, 30_000L);
    }

    @Inject
    public ToolRuntime(PermissionEngine userRules,
        @com.jujin.freeway.ioc.annotation.Symbol("${tool.resource.waitMs:30000}")
        long resourceWaitMs) {
        this.userRules = userRules;
        this.resourceWaitMs = Math.max(0L, resourceWaitMs);
    }

    private RunState state() {
        var s = runState.get();
        if (s == null) {
            s = new RunState();
            runState.set(s);
        }
        return s;
    }

    /**
     * Start a fresh tool-loop scope on the calling thread. Must be closed in a
     * finally/try-with-resources; closing interrupts only this scope's abandoned
     * workers. Nested calls restore the previous scope.
     */
    public RunScope beginRun() {
        RunState previous = runState.get();
        RunState next = new RunState();
        runState.set(next);
        return new RunScope(previous, next);
    }

    /** 绑定当前运行线程的会话（工具调用排队/隔离用）；由 ChatAgent 在 run 开始/结束设置。 */
    public void setSessionId(String sid) {
        if (sid == null || sid.isBlank()) sessionId.remove();
        else sessionId.set(sid);
    }

    public void clearSessionId() { sessionId.remove(); }

    /** 审计出口（默认 NOOP）；异常在发送处吞掉，不影响工具执行。 */
    public void setAuditSink(ToolAuditSink sink) {
        this.auditSink = sink != null ? sink : ToolAuditSink.NOOP;
    }

    /** 资源计数快照：acquired/busy/active/abandoned。 */
    public Map<String, Object> snapshot() {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("acquired", acquiredCount.sum());
        m.put("busy", busyCount.sum());
        m.put("active", activePermits.get());
        m.put("abandoned", abandonedTotal.sum());
        return m;
    }

    /** 测试/运维：清零累计计数（不影响在途许可）。 */
    public void resetResourceCounters() {
        acquiredCount.reset();
        busyCount.reset();
        abandonedTotal.reset();
    }

    /** 清除某会话的工具许可表（clearSession；不影响正在执行的租约释放）。 */
    public void clearSessionPermissions(String sid) {
        if (sid != null) sessionByTool.remove(sid);
    }

    /** 分发一次工具调用（不可挂起语义 — 诊断循环等无恢复能力的调用方）。 */
    public String dispatch(ToolFace face, String toolName, JsonObject args) {
        return dispatch(face, toolName, args, false, null);
    }

    /** 分发（可挂起）。 */
    public String dispatch(ToolFace face, String toolName, JsonObject args, boolean suspendOnAsk) {
        return dispatch(face, toolName, args, suspendOnAsk, null, ApprovalScope.ask());
    }

    /** 分发并透出守卫判定 — AgentRunner/复核层的入口（legacy 警告注入由消费方自理）。 */
    public DispatchResult dispatchWithVerdict(ToolFace face, String toolName, JsonObject args) {
        return dispatchWithVerdict(face, toolName, args, false, ApprovalScope.ask());
    }

    /** 同上（可挂起）— AgentRunner 的 HITL 语义经由本入口（suspendOnAsk=true 抛 PendingApproval）。 */
    public DispatchResult dispatchWithVerdict(ToolFace face, String toolName, JsonObject args,
                                              boolean suspendOnAsk) {
        return dispatchWithVerdict(face, toolName, args, suspendOnAsk, ApprovalScope.ask());
    }

    /** 同上（带会话审批上下文：模式 + 本会话「总是允许」记忆）。 */
    public DispatchResult dispatchWithVerdict(ToolFace face, String toolName, JsonObject args,
                                              boolean suspendOnAsk, ApprovalScope scope) {
        return dispatchCore(face, toolName, args, suspendOnAsk, null, scope, Map.of(), false);
    }

    /** 恢复路径：带预决策与审批上下文。 */
    public DispatchResult dispatchWithVerdict(ToolFace face, String toolName, JsonObject args,
                                              boolean suspendOnAsk,
                                              PermissionEngine.Decision preDecision,
                                              ApprovalScope scope) {
        return dispatchCore(face, toolName, args, suspendOnAsk, preDecision, scope, Map.of(), false);
    }

    /** Nested resume path: approved decisions for inner tools discovered by an outer proxy. */
    public DispatchResult dispatchWithVerdict(ToolFace face, String toolName, JsonObject args,
                                              boolean suspendOnAsk,
                                              PermissionEngine.Decision preDecision,
                                              ApprovalScope scope,
                                              Map<String, ApprovalDecision> nestedApprovals) {
        return dispatchCore(face, toolName, args, suspendOnAsk, preDecision, scope,
            nestedApprovals, true);
    }

    /**
     * 分发一次工具调用。永远返回文本（结果直接进 LLM 上下文）；两条例外：
     * 守卫 HARD → {@link AbortedException}；审批待决且调用方声明可挂起 →
     * {@link PendingApprovalException}。
     *
     * @param preDecision  恢复路径的预决策（HITL 批准后复用原 call id 续跑——
     *                     防决策失配，见 assessment 防御细节 #1）；ALLOW/DENY 压过
     *                     owner 与用户规则；null = 无预决策
     */
    public String dispatch(ToolFace face, String toolName, JsonObject args,
                           boolean suspendOnAsk, PermissionEngine.Decision preDecision) {
        return dispatch(face, toolName, args, suspendOnAsk, preDecision, ApprovalScope.ask());
    }

    /** 同上（带审批上下文）。 */
    public String dispatch(ToolFace face, String toolName, JsonObject args,
                           boolean suspendOnAsk, PermissionEngine.Decision preDecision,
                           ApprovalScope scope) {
        return dispatchReply(face, toolName, args, suspendOnAsk, preDecision, scope).text();
    }

    /** 带状态分发 — 工具实现可返回 {@link ToolReply}；旧工具字符串自动 legacy 包装。 */
    public ToolReply dispatchReply(ToolFace face, String toolName, JsonObject args) {
        return dispatchReply(face, toolName, args, false, null, ApprovalScope.ask());
    }

    public ToolReply dispatchReply(ToolFace face, String toolName, JsonObject args,
                                   boolean suspendOnAsk, PermissionEngine.Decision preDecision) {
        return dispatchReply(face, toolName, args, suspendOnAsk, preDecision, ApprovalScope.ask());
    }

    public ToolReply dispatchReply(ToolFace face, String toolName, JsonObject args,
                                   boolean suspendOnAsk, PermissionEngine.Decision preDecision,
                                   ApprovalScope scope) {
        var raw = dispatchCore(face, toolName, args, suspendOnAsk, preDecision, scope, Map.of(), false);
        // legacy 行为保持：SUSPECTED 把静态警告注入结果让 LLM 自纠（复核层接线前缺省）
        if (raw.verdict().kind() == ToolLoopGuard.Kind.SUSPECTED) {
            String decorated = raw.reply().text() + "\n\n⚠️ [循环守卫] " + raw.verdict().reason()
                + " — 若你在重复相同调用，请停止重试并改换策略或直接给出结论。";
            return raw.reply().withText(decorated);
        }
        return raw.reply();
    }

    /**
     * Execute an adapter-proxied tool through the normal preflight/guard/audit path.
     *
     * <p>MCP stage-3's {@code mcp_call_tool} is a proxy because individual schemas do
     * not fit the tool list. Its inner call must not call {@code ToolDef.execute}
     * directly: that would skip HITL, per-tool permission rules, loop guard and audit.
     * The caller passes the face that actually owns the target tool. If the inner
     * preflight is ASK only because of the HEAVY default, an explicitly approved outer
     * proxy call (HITL pre-decision or explicit user ALLOW for the proxy tool) covers
     * it; DENY and explicit ASK rules still apply. The outer call is itself HEAVY for
     * stage-3, so it cannot be bypassed by AUTO.
     */
    public ToolReply dispatchNested(ToolFace face, String toolName, JsonObject args) {
        var ctx = invocationContext.get();
        if (ctx == null) {
            return ToolReply.error("nested tool dispatch requires an active tool invocation",
                ToolErrorKind.INVALID_ARGUMENT);
        }
        Preflight pf = preflight(face, toolName, args, ctx.scope());
        if (pf.decision() == PermissionEngine.Decision.ASK) {
            var approved = ctx.nestedApprovals().get(nestedApprovalKey(toolName, args));
            if (approved != null) {
                if (!approved.approved()) {
                    var denied = dispatchWithVerdict(face, toolName, args, false,
                        PermissionEngine.Decision.DENY, ctx.scope()).reply();
                    return approved.comment().isBlank() ? denied
                        : denied.withText(denied.text() + "：" + approved.comment());
                }
                var effective = mergeApprovedArgs(args, approved.modifiedArgs());
                var reply = dispatchWithVerdict(face, toolName, effective, false,
                    PermissionEngine.Decision.ALLOW, ctx.scope()).reply();
                if (approved.remember() && pf.def() != null && !pf.def().alwaysAsk()) {
                    ctx.scope().remember(toolName, effective != null ? effective.toMap() : Map.of());
                }
                return approved.comment().isBlank() ? reply
                    : reply.withText(reply.text() + "\n\n[批准备注] " + approved.comment());
            }
            if (pf.ruleName() == null && ctx.callerApproved()
                    && defaultAskCoveredByOuter(pf)) {
                return dispatchWithVerdict(face, toolName, args, false,
                    PermissionEngine.Decision.ALLOW, ctx.scope()).reply();
            }
            if (!ctx.nestedSuspend()) {
                // Non-recoverable tool loops (diagnosis/research) keep the old text fallback.
                return dispatchWithVerdict(face, toolName, args, false, null,
                    ctx.scope()).reply();
            }
            audit(toolName, pf.def(), args, ToolAuditEvent.Status.APPROVAL_REQUIRED, null, 0L,
                null, pf.reason());
            throw new PendingApprovalException(toolName, args, pf.reason(),
                pf.def() != null && pf.def().readOnly(),
                pf.def() != null && pf.def().alwaysAsk());
        }
        return dispatchWithVerdict(face, toolName, args, false, null, ctx.scope()).reply();
    }

    /** A proxy-approved outer covers a default inner ASK, but never alwaysAsk/TRADE. */
    private static boolean defaultAskCoveredByOuter(Preflight pf) {
        var def = pf.def();
        return def != null && !def.alwaysAsk() && def.sideEffect() != ToolDef.SideEffect.TRADE;
    }

    /** Stable lookup key used to match a nested approval card to its exact inner call. */
    public static String nestedApprovalKey(String toolName, JsonObject args) {
        return toolName + "|" + CanonicalJson.of(args != null ? args.toMap() : Map.of());
    }

    private static JsonObject mergeApprovedArgs(JsonObject base, Map<String, Object> overrides) {
        if (overrides == null || overrides.isEmpty()) return base;
        var map = new java.util.LinkedHashMap<String, Object>();
        if (base != null) map.putAll(base.toMap());
        map.putAll(overrides);
        return com.jujin.freeway.commons.json.JsonUtils.parseObject(
            com.jujin.freeway.commons.json.JsonUtils.toJson(map));
    }

    /**
     * 审批预检 — 只判定不执行。
     *
     * <p>判定顺序（与 dispatchCore 完全一致）：
     * <ol>
     *   <li>用户 DENY / ASK 规则（优先级最高，模式与记忆都不能压过）</li>
     *   <li>{@link ApprovalMode#READONLY}：非只读一律拒绝</li>
     *   <li>用户显式 ALLOW 规则（压过 owner 缺省与 alwaysAsk 硬闸）</li>
     *   <li>{@code ToolDef.alwaysAsk()} 硬闸（AUTO / 记忆 / owner 缺省都不能绕过）</li>
     *   <li>owner 的 {@link Ability#autoAllow}（单一真源）</li>
     *   <li>{@link ApprovalMode#AUTO}：可逆写操作自动批准</li>
     *   <li>本会话「总是允许」记忆（工具 + 完全相同的参数）</li>
     *   <li>其余一律 ASK（fail-closed）</li>
     * </ol>
     *
     * <p>未知工具返回 {@code decision=ALLOW, def=null}：它不会被当成审批卡，
     * 实际执行由 dispatchCore 返回 "Unknown tool" 文本。
     */
    public Preflight preflight(ToolFace face, String toolName, JsonObject args,
                               ApprovalScope scope) {
        ToolDef def = face != null ? face.tool(toolName) : null;
        if (def == null) {
            return new Preflight(PermissionEngine.Decision.ALLOW, "unknown tool", null, null, null);
        }
        Map<String, Object> argsMap = args != null ? args.toMap() : Map.of();
        ApprovalMode mode = scope != null ? scope.mode() : ApprovalMode.ASK;

        var user = userRules.evaluate(toolName, argsMap, null);
        if (user.decision() == PermissionEngine.Decision.DENY) {
            return new Preflight(PermissionEngine.Decision.DENY, user.reason(), user.ruleName(),
                def, face.ownerOf(toolName));
        }
        if (user.decision() == PermissionEngine.Decision.ASK) {
            return new Preflight(PermissionEngine.Decision.ASK, user.reason(), user.ruleName(),
                def, face.ownerOf(toolName));
        }

        boolean readOnly = def.readOnly();
        if (mode == ApprovalMode.READONLY && !readOnly) {
            return new Preflight(PermissionEngine.Decision.DENY,
                "当前会话为只读模式（/mode ask 恢复写入审批）", null, def, face.ownerOf(toolName));
        }

        Ability owner = face.ownerOf(toolName);

        // 资金交易：任何模式/记忆/显式 ALLOW 之外都不能静默放行——永远逐次确认。
        if (def.sideEffect() == ToolDef.SideEffect.TRADE) {
            return new Preflight(PermissionEngine.Decision.ASK,
                "交易类工具必须逐次确认" + (owner != null ? " · owner=" + owner.id() : ""),
                null, def, owner);
        }

        // 显式用户 ALLOW：压过 owner 缺省、AUTO 门槛与 alwaysAsk 硬闸（用户明确写的规则优先；
        // heavy 工具也允许用户显式放行）。
        if (user.decision() == PermissionEngine.Decision.ALLOW && user.ruleName() != null) {
            return new Preflight(PermissionEngine.Decision.ALLOW, user.reason(), user.ruleName(),
                def, owner);
        }

        if (def.alwaysAsk()) {
            return new Preflight(PermissionEngine.Decision.ASK,
                "高风险操作（必须逐次确认）" + (owner != null ? " · owner=" + owner.id() : ""),
                null, def, owner);
        }

        // HEAVY：owner.autoAllow / AUTO / remembered 都不能绕过；只有显式用户 ALLOW（上方）
        // 或 owner 自己的显式 opt-in（MCP_APPROVAL=allow）可以。该 opt-in 只覆盖
        // 用户配置的 allow，不会让 AUTO/记忆/owner 默认策略绕过 HEAVY。
        if (def.resourceClass() == ToolDef.ResourceClass.HEAVY
                && !(owner != null && owner.autoAllowHeavy(toolName, readOnly))) {
            return new Preflight(PermissionEngine.Decision.ASK,
                "重型资源工具需要逐次确认" + (owner != null ? " · owner=" + owner.id() : ""),
                null, def, owner);
        }

        boolean ownerAllowed = owner != null && owner.autoAllow(toolName, readOnly);
        if (ownerAllowed) {
            return new Preflight(PermissionEngine.Decision.ALLOW,
                "owner=" + (owner != null ? owner.id() : "unknown"), null, def, owner);
        }

        if (mode == ApprovalMode.AUTO && !readOnly && owner != null) {
            // owner 未知时 AUTO 也不放行：无法确认工具归属策略就保持 fail-closed
            return new Preflight(PermissionEngine.Decision.ALLOW,
                "当前会话为自动批准模式（AUTO）", null, def, owner);
        }

        if (scope != null && scope.isRemembered(toolName, argsMap)) {
            return new Preflight(PermissionEngine.Decision.ALLOW,
                "本会话已记住同类批准", null, def, owner);
        }

        return new Preflight(PermissionEngine.Decision.ASK,
            "owner=" + (owner != null ? owner.id() : "unknown")
                + " readOnly=" + readOnly, null, def, owner);
    }

    /** 分发核心 — 产出未装饰结果 + 守卫判定；HARD 抛 {@link AbortedException}（红线不变）。 */
    private DispatchResult dispatchCore(ToolFace face, String toolName, JsonObject args,
                                        boolean suspendOnAsk, PermissionEngine.Decision preDecision,
                                        ApprovalScope scope,
                                        Map<String, ApprovalDecision> nestedApprovals,
                                        boolean nestedSuspend) {
        var run = state();
        if (run.aborted.get()) {
            audit(toolName, face != null ? face.tool(toolName) : null, args,
                ToolAuditEvent.Status.CANCELLED, null, 0L, null, "guard_aborted");
            return raw("工具循环已被守卫终止（先前触发死循环判定）— 请直接给出结论");
        }
        ToolDef def = face.tool(toolName);
        if (def == null) {
            var reply = ToolReply.error("Unknown tool: " + toolName,
                ToolErrorKind.INVALID_ARGUMENT);
            audit(toolName, null, args, ToolAuditEvent.Status.FAILED,
                ToolErrorKind.INVALID_ARGUMENT.wire(), 0L, reply, "未知工具");
            return new DispatchResult(reply.text(), ToolLoopGuard.Verdict.OK, reply);
        }

        Map<String, Object> argsMap = args != null ? args.toMap() : Map.of();
        boolean preAllow = preDecision == PermissionEngine.Decision.ALLOW;
        boolean preDeny = preDecision == PermissionEngine.Decision.DENY;
        boolean callerApproved = preAllow;
        if (preDeny) {
            // 用户显式拒绝 — 即便只读也拦（预决策压过 owner 与用户规则层）
            LOG.info("Tool {} denied by HITL pre-decision DENY", toolName);
            audit(toolName, def, args, ToolAuditEvent.Status.DENIED, null, 0L, null,
                "pre_decision_deny");
            return raw("用户拒绝执行该工具: " + toolName);
        }

        if (preAllow) {
            LOG.info("Tool {} resumed with pre-decision ALLOW (HITL approved)", toolName);
        } else {
            // 审批单一判定入口 = preflight（用户规则 → 模式 → owner → 硬闸 → 会话记忆）。
            // dispatch 与 AgentRunner 的批预检共用同一实现，避免两条路径各发明一套顺序。
            Preflight pf = preflight(face, toolName, args, scope);
            switch (pf.decision()) {
                case DENY -> {
                    LOG.info("Tool {} denied by [{}]: {}", toolName, pf.ruleName(), pf.reason());
                    String label = pf.ruleName() != null ? pf.ruleName() : "权限策略";
                    audit(toolName, def, args, ToolAuditEvent.Status.DENIED, null, 0L, null,
                        pf.reason() != null ? pf.reason() : label);
                    return raw("工具调用被拒绝（" + label + "）: " + pf.reason());
                }
                case ASK -> {
                    audit(toolName, def, args, ToolAuditEvent.Status.APPROVAL_REQUIRED, null,
                        0L, null, pf.reason());
                    return raw(awaitApproval(face, toolName, args, pf.reason(), suspendOnAsk));
                }
                default -> {
                    if (pf.ruleName() != null) {
                        LOG.info("Tool {} allowed by [{}]: {}", toolName, pf.ruleName(), pf.reason());
                        callerApproved = true; // explicit user rule, not owner/AUTO default
                    }
                }
            }
        }

        // 3) 执行（带预算）+ 守卫记结果
        long t0 = System.currentTimeMillis();
        ToolReply reply;
        String errorCategory = null;
        var previousInvocation = invocationContext.get();
        invocationContext.set(new InvocationContext(scope, callerApproved, nestedApprovals, nestedSuspend));
        try {
            reply = executeWithRetry(def, args);
        } catch (CancelledException e) {
            audit(toolName, def, args, ToolAuditEvent.Status.CANCELLED, null,
                System.currentTimeMillis() - t0, null, "cancelled");
            throw e;
        } catch (AbortedException e) {
            // Nested adapter calls share the guard; a HARD decision must terminate
            // the tool loop, never be wrapped into an ordinary error reply.
            audit(toolName, def, args, ToolAuditEvent.Status.CANCELLED, null,
                System.currentTimeMillis() - t0, null, "guard_aborted");
            throw e;
        } catch (PendingApprovalException e) {
            // A proxy may discover an inner ASK only while executing. Let it reach
            // AgentRunner as a recoverable suspension instead of an error text.
            throw e;
        } catch (Exception e) {
            reply = ToolReply.error("Error: " + e.getMessage(), ToolErrorClassifier.classify(e));
            LOG.debug("Tool {} failed: {}", toolName, e.getMessage());
        } finally {
            if (previousInvocation == null) invocationContext.remove();
            else invocationContext.set(previousInvocation);
        }
        // 失败类别进守卫第 4 层；legacy 仅识别明确的错误前缀，避免误伤成功载荷
        if (!reply.ok()) {
            errorCategory = reply.errorKind().wire();
        } else if (reply.legacy()) {
            errorCategory = ToolErrorClassifier.legacyContractCategory(reply.text());
        }

        // 每次调用一行 [tool-call]（脚本按状态统计降级率）；降级另打 WARN 供告警
        long elapsed = System.currentTimeMillis() - t0;
        String status = reply.legacy() ? "legacy"
            : !reply.ok() ? "failed" : reply.degraded() ? "degraded" : "ok";
        LOG.info("[tool-call] {} status={} elapsed={}ms", toolName, status, elapsed);
        if (reply.degraded()) {
            Object reason = reply.meta().get("degradedReason");
            LOG.warn("[tool-degraded] {} ({}ms): {}", toolName, elapsed,
                reason != null ? reason : preview(reply.text()));
        }
        auditExecution(toolName, def, args, reply, elapsed);

        var verdict = run.guard.onResult(new ToolLoopGuard.Call(
            toolName, CanonicalJson.of(argsMap), reply.text(),
            System.currentTimeMillis(), !def.readOnly(), errorCategory));
        if (verdict.kind() == ToolLoopGuard.Kind.HARD) {
            run.aborted.set(true);
            LOG.warn("ToolLoopGuard HARD stop: {} — 后续工具调用全部拒绝", verdict.reason());
            throw new AbortedException("工具循环守卫中止: " + verdict.reason());
        }
        if (verdict.kind() == ToolLoopGuard.Kind.SUSPECTED) {
            LOG.info("ToolLoopGuard suspected: {}", verdict.reason());
        }
        return new DispatchResult(reply.text(), verdict, reply);
    }

    /** 日志预览：单行、截断 160 字符（不打印完整结果，避免日志刷屏）。 */
    private static String preview(String text) {
        if (text == null) return "";
        String s = text.replace('\n', ' ').strip();
        return s.length() <= 160 ? s : s.substring(0, 160) + "…";
    }

    // ── 审计（D2c-1）──────────────────────────────────────

    private void auditExecution(String toolName, ToolDef def, JsonObject args,
                                ToolReply reply, long elapsedMs) {
        ToolAuditEvent.Status status;
        String kind = reply.errorKind() == null ? null : reply.errorKind().wire();
        if (reply.ok()) {
            status = ToolAuditEvent.Status.OK;
        } else if (reply.errorKind() == ToolErrorKind.TIMEOUT) {
            status = ToolAuditEvent.Status.TIMEOUT;
        } else if (reply.errorKind() == ToolErrorKind.RESOURCE_BUSY) {
            status = ToolAuditEvent.Status.RESOURCE_BUSY;
        } else {
            status = ToolAuditEvent.Status.FAILED;
        }
        audit(toolName, def, args, status, kind, elapsedMs, reply, kind);
    }

    private void audit(String tool, ToolDef def, JsonObject args, ToolAuditEvent.Status status,
                       String errorKind, long elapsedMs, ToolReply reply, String reason) {
        var sink = auditSink;
        if (sink == null) return;
        try {
            Map<String, Object> argsMap = args != null ? args.toMap() : Map.of();
            String sid = sessionId.get();
            String fingerprint = ApprovalScope.fingerprint(tool, argsMap);
            sink.emit(new ToolAuditEvent(
                "ta-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                System.currentTimeMillis(),
                sid == null ? "" : sid,
                tool,
                fingerprint,
                def != null ? def.resourceClass() : null,
                def != null ? def.sideEffect() : null,
                status,
                errorKind,
                elapsedMs,
                reply != null ? reply.text().length() : 0,
                reply != null && reply.degraded(),
                reply != null && reply.legacy(),
                reason == null ? "" : reason));
        } catch (Throwable ignored) {
            // 审计是旁路：异常绝不改变工具结果
        }
    }

    private DispatchResult raw(String output) {
        return new DispatchResult(output, ToolLoopGuard.Verdict.OK, ToolReply.legacy(output));
    }

    /** 工具输出降级阈值 — 超过则截断进上下文（不再提供 _detail 分段取回：无读取方）。 */
    static final int RESULT_TRUNCATE_CHARS = 20_000;

    /**
     * 只读工具的一次自动重试 — 只对可重试的错误类别、只对 readOnly 工具。
     *
     * <p>写工具、审批工具、legacy 字符串工具永不自动重试；参数错误/鉴权/404 也不重试。
     * 重试在 ToolRuntime 内完成，守卫只看到最终结果（一次调用）。
     */
    private ToolReply executeWithRetry(ToolDef def, JsonObject args) throws Exception {
        ToolReply reply = executeWithBudget(def, args);
        if (!def.readOnly() || reply.ok() || reply.legacy()) return reply;
        var kind = reply.errorKind();
        if (kind == null || !kind.retryableReadOnly()) return reply;

        if (Thread.currentThread().isInterrupted()) {
            throw new CancelledException("工具重试前已收到停止请求: " + def.name());
        }
        try {
            Thread.sleep(250L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancelledException("工具重试被停止: " + def.name());
        }
        LOG.info("[tool-retry] {} kind={} attempt=2/2", def.name(), kind.wire());
        return executeWithBudget(def, args);
    }

    /** 预算内执行 — 超时放弃等待并返回错误文本（虚拟线程继续跑完但结果被弃）。 */
    private ToolReply executeWithBudget(ToolDef def, JsonObject args) throws Exception {
        long budget = def.timeoutMs() > 0 ? def.timeoutMs() : DEFAULT_TIMEOUT_MS;
        var permit = acquirePermits(def);
        if (permit.error() != null) return permit.error();
        var ref = new AtomicReference<ToolReply>();
        // A tool executor runs on a fresh virtual thread. Nested ToolRuntime calls
        // (MCP adapter proxies) need the same guard/session, otherwise they silently
        // start a new loop guard and lose session resource isolation.
        var inheritedRun = state();
        var inheritedSession = sessionId.get();
        var inheritedInvocation = invocationContext.get();
        var raised = new AtomicReference<RuntimeException>();
        Thread worker;
        try {
            worker = Thread.ofVirtual().name("tool-" + def.name()).start(() -> {
                runState.set(inheritedRun);
                if (inheritedSession != null) sessionId.set(inheritedSession);
                if (inheritedInvocation != null) invocationContext.set(inheritedInvocation);
                try { ref.set(def.executeReply(args)); }
                catch (RuntimeException e) {
                    if (e instanceof PendingApprovalException || e instanceof AbortedException
                            || e instanceof CancelledException) {
                        raised.set(e);
                    } else {
                        ref.set(ToolReply.error("Error: " + e.getMessage(),
                            ToolErrorClassifier.classify(e)));
                    }
                } catch (Exception e) {
                    ref.set(ToolReply.error("Error: " + e.getMessage(),
                        ToolErrorClassifier.classify(e)));
                } finally {
                    runState.remove();
                    sessionId.remove();
                    invocationContext.remove();
                    permit.release();
                }
            });
        } catch (Throwable startFail) {
            permit.release();   // worker 启动失败：许可立即归还
            throw startFail;
        }
        try {
            worker.join(budget);
        } catch (InterruptedException e) {
            worker.interrupt();
            Thread.currentThread().interrupt();
            throw new CancelledException("工具执行被停止: " + def.name());
        }
        if (worker.isAlive()) {
            if (inheritedRun.abandonedCount.incrementAndGet() > ABANDONED_MAX) {
                inheritedRun.abandonedCount.decrementAndGet();
                LOG.error("Tool {} exceeded budget and {} workers already abandoned — circuit-break",
                    def.name(), ABANDONED_MAX);
                worker.interrupt();
                return ToolReply.error(
                    "Error: 工具执行超时且被弃 worker 数达上限（慢源熔断）— 请检查数据源健康",
                    ToolErrorKind.UPSTREAM);
            }
            inheritedRun.abandonedWorkers.add(worker);
            abandonedTotal.increment();
            LOG.warn("Tool {} exceeded budget {}ms — abandoning worker ({} in flight)",
                def.name(), budget, inheritedRun.abandonedCount.get());
            return ToolReply.error("工具执行超时（" + budget + "ms）— 请改用其他数据源或稍后重试",
                ToolErrorKind.TIMEOUT);
        }
        inheritedRun.abandonedWorkers.remove(worker);
        RuntimeException failed = raised.get();
        if (failed != null) {
            if (failed instanceof AbortedException) inheritedRun.aborted.set(true);
            throw failed;
        }
        ToolReply r = ref.get();
        if (r == null) return ToolReply.error("Error: 工具无返回", ToolErrorKind.UPSTREAM);
        return degradeLargeResult(def, r);
    }

    /** 资源许可：全局（工具级）→ 会话（会话+工具级）；0 = 不限制。 */
    private Permit acquirePermits(ToolDef def) throws CancelledException {
        int max = def.maxConcurrent();
        if (max <= 0) return Permit.NONE;
        long start = System.currentTimeMillis();
        String sid = sessionId.get();
        var global = globalByTool.computeIfAbsent(def.name(),
            k -> new java.util.concurrent.Semaphore(max, true));
        java.util.concurrent.Semaphore sessionSem = null;
        if (sid != null && !sid.isBlank()) {
            sessionSem = sessionByTool
                .computeIfAbsent(sid, k -> new java.util.concurrent.ConcurrentHashMap<>())
                .computeIfAbsent(def.name(), k -> new java.util.concurrent.Semaphore(1, true));
        }
        boolean globalHeld = false;
        try {
            if (!global.tryAcquire(resourceWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                busyCount.increment();
                return Permit.busy(def.name(), sid, start, max, "全局");
            }
            globalHeld = true;
            if (sessionSem != null) {
                long remaining = Math.max(1L, resourceWaitMs - (System.currentTimeMillis() - start));
                if (!sessionSem.tryAcquire(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    global.release();
                    globalHeld = false;
                    busyCount.increment();
                    return Permit.busy(def.name(), sid, start, max, "会话");
                }
                LOG.info("[tool-resource] tool={} session={} waitedMs={} permits={}/session",
                    def.name(), sid, System.currentTimeMillis() - start, max);
                return acquired(global, sessionSem);
            }
            LOG.info("[tool-resource] tool={} session={} waitedMs={} permits={}",
                def.name(), sid == null ? "-" : sid, System.currentTimeMillis() - start, max);
            return acquired(global, null);
        } catch (InterruptedException e) {
            if (globalHeld) global.release();
            Thread.currentThread().interrupt();
            throw new CancelledException("工具资源等待被停止: " + def.name());
        }
    }

    /** 租约：worker finally 释放（超时弃置的 worker 也必须持有到真正结束）。 */
    private record Permit(java.util.concurrent.Semaphore global,
                          java.util.concurrent.Semaphore session,
                          ToolReply error,
                          Runnable onRelease) {
        static final Permit NONE = new Permit(null, null, null, null);

        static Permit busy(String tool, String sid, long start, int max, String level,
                           ToolReply error) {
            return new Permit(null, null, error, null);
        }

        static Permit busy(String tool, String sid, long start, int max, String level) {
            LOG.warn("[tool-resource] tool={} session={} waitedMs={} permits={} — {} 信号量排队超时",
                tool, sid == null ? "-" : sid, System.currentTimeMillis() - start, max, level);
            return new Permit(null, null, ToolReply.error(
                "工具资源繁忙（" + tool + " 排队超时 " + (System.currentTimeMillis() - start)
                    + "ms）— 请稍后重试或减少并发", ToolErrorKind.RESOURCE_BUSY), null);
        }

        void release() {
            if (session != null) session.release();
            if (global != null) global.release();
            if (onRelease != null) onRelease.run();
        }
    }

    private Permit acquired(java.util.concurrent.Semaphore global,
                            java.util.concurrent.Semaphore session) {
        acquiredCount.increment();
        activePermits.incrementAndGet();
        return new Permit(global, session, null, () -> activePermits.decrementAndGet());
    }

    /**
     * 大结果降级（第三道防线）：超过阈值时截断进上下文，避免大 JSON/长报告撑爆上下文。
     *
     * <p>此前文案还承诺可用 {@code {"tool":"X","_detail":seq,"offset":M}} 分段取回，但读取端
     * 从未接线、无任何调用方——已随之删除，也不再向模型承诺不存在的取回通道。
     */
    private ToolReply degradeLargeResult(ToolDef def, ToolReply reply) {
        String result = reply.text();
        int cap = def.maxOutputChars() > 0 ? def.maxOutputChars() : RESULT_TRUNCATE_CHARS;
        if (result.length() <= cap) return reply;
        String preview = result.substring(0, cap);
        LOG.info("Tool {} result {} chars → truncated at {}", def.name(), result.length(), cap);
        String text = preview + "\n\n⚠️ [结果降级] 全文共 " + result.length()
            + " 字符，已截断为前 " + cap + " 字符（输出上限 " + cap + "）。";
        if (!reply.ok()) {
            // 错误结果截断仍必须是错误：不能把大错误文本伪装成 degraded 成功。
            return reply.withText(text);
        }
        var meta = new java.util.LinkedHashMap<String, Object>(reply.meta());
        meta.put("degradedReason", "输出超上限截断（上限 " + cap + " 字符，全文 "
            + result.length() + "）");
        return new ToolReply(text, true, true, reply.legacy(), meta);
    }

    /** 待审批出口：可挂起调用方抛异常走恢复流；其余返回待审批文本（原语义）。 */
    private String awaitApproval(ToolFace face, String toolName, JsonObject args,
                                 String why, boolean suspendOnAsk) {
        LOG.info("Tool {} awaits approval ({})", toolName, why);
        if (suspendOnAsk) {
            var def = face != null ? face.tool(toolName) : null;
            throw new PendingApprovalException(toolName, args, why,
                def != null && def.readOnly(), def != null && def.alwaysAsk());
        }
        return "工具调用待人工审批（" + why + "）"
            + " — 请改用其他数据源或直接给出结论";
    }

    /** 当前线程守卫的调用证据（旧→新）——复核层（ReviewPolicy）消费。 */
    public java.util.List<ToolLoopGuard.Call> evidence() {
        return state().guard.evidence();
    }
}
