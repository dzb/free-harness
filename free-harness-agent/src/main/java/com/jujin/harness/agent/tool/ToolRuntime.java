package com.jujin.harness.agent.tool;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;
import java.util.LinkedHashMap;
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

    /**
     * 一次工具分发的原始产物 — 供自由循环执行器（AgentRunner/复核层）消费 verdict。
     * {@code output} 为未装饰的原始结果（SUSPECTED 警告注入是 legacy dispatch 的行为，
     * 不在此处）。
     */
    public record DispatchResult(String output, ToolLoopGuard.Verdict verdict) {}

    /** 审批挂起 — 调用方声明 suspendOnAsk 时抛出（chat 有会话可恢复；诊断循环不可挂起走文本）。 */
    public static final class PendingApprovalException extends RuntimeException {
        public final String toolName;
        public final JsonObject args;
        public final String reason;
        public PendingApprovalException(String toolName, JsonObject args, String reason) {
            super(reason);
            this.toolName = toolName;
            this.args = args;
            this.reason = reason;
        }
    }

    private final PermissionEngine userRules;
    private final ThreadLocal<ToolLoopGuard> guard = ThreadLocal.withInitial(ToolLoopGuard::new);
    private final ThreadLocal<Boolean> aborted = ThreadLocal.withInitial(() -> Boolean.FALSE);
    // 轮次 4 修复 #5：超预算弃置的 worker 此前无登记无上限——慢源 + 多并发 run 下
    // 无界累积（每个持有 MCP/SQLite/限流配额直到自然跑完）。登记后 resetRun 批量
    // 中断 + 全局上限熔断。
    private static final java.util.Set<Thread> ABANDONED = java.util.Collections
        .synchronizedSet(java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));
    private static final int ABANDONED_MAX = 32;
    private final java.util.concurrent.atomic.AtomicInteger abandonedCount =
        new java.util.concurrent.atomic.AtomicInteger();

    @Inject
    public ToolRuntime(PermissionEngine userRules) {
        this.userRules = userRules;
    }

    /** 分发一次工具调用（不可挂起语义 — 诊断循环等无恢复能力的调用方）。 */
    public String dispatch(ToolFace face, String toolName, JsonObject args) {
        return dispatch(face, toolName, args, false, null);
    }

    /** 分发（可挂起）。 */
    public String dispatch(ToolFace face, String toolName, JsonObject args, boolean suspendOnAsk) {
        return dispatch(face, toolName, args, suspendOnAsk, null);
    }

    /** 分发并透出守卫判定 — AgentRunner/复核层的入口（legacy 警告注入由消费方自理）。 */
    public DispatchResult dispatchWithVerdict(ToolFace face, String toolName, JsonObject args) {
        return dispatchWithVerdict(face, toolName, args, false);
    }

    /** 同上（可挂起）— AgentRunner 的 HITL 语义经由本入口（suspendOnAsk=true 抛 PendingApproval）。 */
    public DispatchResult dispatchWithVerdict(ToolFace face, String toolName, JsonObject args,
                                              boolean suspendOnAsk) {
        return dispatchCore(face, toolName, args, suspendOnAsk, null);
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
        var raw = dispatchCore(face, toolName, args, suspendOnAsk, preDecision);
        // legacy 行为保持：SUSPECTED 把静态警告注入结果让 LLM 自纠（复核层接线前缺省）
        if (raw.verdict().kind() == ToolLoopGuard.Kind.SUSPECTED) {
            return raw.output() + "\n\n⚠️ [循环守卫] " + raw.verdict().reason()
                + " — 若你在重复相同调用，请停止重试并改换策略或直接给出结论。";
        }
        return raw.output();
    }

    /** 分发核心 — 产出未装饰结果 + 守卫判定；HARD 抛 {@link AbortedException}（红线不变）。 */
    private DispatchResult dispatchCore(ToolFace face, String toolName, JsonObject args,
                                        boolean suspendOnAsk, PermissionEngine.Decision preDecision) {
        if (aborted.get()) {
            return raw("工具循环已被守卫终止（先前触发死循环判定）— 请直接给出结论");
        }
        ToolDef def = face.tool(toolName);
        if (def == null) return raw("Unknown tool: " + toolName);

        Map<String, Object> argsMap = args != null ? args.toMap() : Map.of();
        boolean preAllow = preDecision == PermissionEngine.Decision.ALLOW;
        boolean preDeny = preDecision == PermissionEngine.Decision.DENY;
        if (preDeny) {
            // 用户显式拒绝 — 即便只读也拦（预决策压过 owner 与用户规则层）
            LOG.info("Tool {} denied by HITL pre-decision DENY", toolName);
            return raw("用户拒绝执行该工具: " + toolName);
        }

        // 1) 用户规则层（显式 DENY/ASK 压过 ability 缺省；预决策 ALLOW 压过一切）
        if (!preAllow) {
            var d = userRules.evaluate(toolName, argsMap, null);
            switch (d.decision()) {
                case DENY:
                    LOG.info("Tool {} denied by user rule [{}]: {}", toolName, d.ruleName(), d.reason());
                    return raw("工具调用被拒绝（" + d.ruleName() + "）: " + d.reason());
                case ASK:
                    return raw(awaitApproval(face, toolName, args, d.reason(), suspendOnAsk));
                default:
                    break;
            }
        } else {
            LOG.info("Tool {} resumed with pre-decision ALLOW (HITL approved)", toolName);
        }

        // 2) owner 审批（单一真源 = Ability.autoAllow；缺省只读放行、写待审批）
        if (!preAllow) {
            Ability owner = face.ownerOf(toolName);
            boolean allowed = owner != null && owner.autoAllow(toolName, def.readOnly());
            if (!allowed) {
                String why = "owner=" + (owner != null ? owner.id() : "unknown")
                    + " readOnly=" + def.readOnly();
                return raw(awaitApproval(face, toolName, args, why, suspendOnAsk));
            }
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
        if (verdict.kind() == ToolLoopGuard.Kind.HARD) {
            aborted.set(Boolean.TRUE);
            LOG.warn("ToolLoopGuard HARD stop: {} — 后续工具调用全部拒绝", verdict.reason());
            throw new AbortedException("工具循环守卫中止: " + verdict.reason());
        }
        if (verdict.kind() == ToolLoopGuard.Kind.SUSPECTED) {
            LOG.info("ToolLoopGuard suspected: {}", verdict.reason());
        }
        return new DispatchResult(result, verdict);
    }

    private DispatchResult raw(String output) {
        return new DispatchResult(output, ToolLoopGuard.Verdict.OK);
    }

    /** 工具输出降级阈值 — 超过则截断进上下文，全文存 detail 缓存（对标 cindy bounded retrieval）。 */
    static final int RESULT_TRUNCATE_CHARS = 20_000;
    /** detail 缓存条数上限（LRU 淘汰最旧）。 */
    private static final int DETAIL_CACHE_MAX = 20;
    /** detail 缓存序号（跨 run 递增，永不复用）。 */
    private final java.util.concurrent.atomic.AtomicLong detailSeq = new java.util.concurrent.atomic.AtomicLong();
    /** 超长结果全文缓存：seq → 全文。 */
    private final Map<Integer, String> detailCache =
        java.util.Collections.synchronizedMap(new LinkedHashMap<>());

    /** LRU 淘汰 — detailCache 写入后调用。 */
    private void evictDetailCache() {
        while (detailCache.size() > DETAIL_CACHE_MAX) {
            Integer oldest = detailCache.keySet().iterator().next();
            detailCache.remove(oldest);
        }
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
            if (abandonedCount.incrementAndGet() > ABANDONED_MAX) {
                abandonedCount.decrementAndGet();
                LOG.error("Tool {} exceeded budget and {} workers already abandoned — circuit-break",
                    def.name(), ABANDONED_MAX);
                worker.interrupt();
                return "Error: 工具执行超时且被弃 worker 数达上限（慢源熔断）— 请检查数据源健康";
            }
            ABANDONED.add(worker);
            LOG.warn("Tool {} exceeded budget {}ms — abandoning worker ({} in flight)",
                def.name(), budget, abandonedCount.get());
            return "工具执行超时（" + budget + "ms）— 请改用其他数据源或稍后重试";
        }
        if (!ABANDONED.isEmpty() && ABANDONED.contains(worker)) ABANDONED.remove(worker);
        String r = ref.get();
        if (r == null) return "Error: 工具无返回";
        return degradeLargeResult(def.name(), r);
    }

    /**
     * 大结果降级（第三道防线，cindy bounded retrieval 对标）：
     * 超过阈值时截断进上下文 + 全文存 detail 缓存。调用方可通过
     * {@code {"tool":"X","_detail":seq,"offset":M}} 二次取回后续段落，
     * 避免大 JSON/长报告撑爆上下文。
     */
    private String degradeLargeResult(String toolName, String result) {
        if (result.length() <= RESULT_TRUNCATE_CHARS) return result;
        long seq = detailSeq.incrementAndGet();
        synchronized (detailCache) { detailCache.put((int) seq, result); evictDetailCache(); }
        String preview = result.substring(0, RESULT_TRUNCATE_CHARS);
        LOG.info("Tool {} result {} chars → truncated (detail seq {})", toolName, result.length(), seq);
        return preview + "\n\n⚠️ [结果降级] 全文共 " + result.length() + " 字符，已截断。"
            + "如需后续段落，请发起工具调用 {\"tool\": \"" + toolName
            + "\", \"_detail\": " + seq + ", \"offset\": " + RESULT_TRUNCATE_CHARS + "}"
            + "（每次返回后续 " + RESULT_TRUNCATE_CHARS + " 字符）。";
    }

    /** detail 取回 — dispatchCore 前置拦截（不走真实工具、不占守卫窗口）。 */
    private String fetchDetail(JsonObject args) {
        if (args == null) return null;
        Object seqObj = args.get("_detail");
        if (!(seqObj instanceof Number n)) return null;
        int seq = n.intValue();
        synchronized (detailCache) {
            String full = detailCache.get(seq);
            if (full == null) return "detail #" + seq + " 已过期或不存在（缓存容量 "
                + DETAIL_CACHE_MAX + " 条）— 请重新发起工具调用";
            int offset = args.getInt("offset") != null ? args.getInt("offset") : 0;
            if (offset < 0 || offset >= full.length())
                return "offset 越界（全文 " + full.length() + " 字符）— offset 应在 [0, "
                    + (full.length() - 1) + "] 范围内";
            int end = Math.min(offset + RESULT_TRUNCATE_CHARS, full.length());
            String segment = full.substring(offset, end);
            String note = end < full.length()
                ? "\n\n⚠️ [段落 " + (offset / RESULT_TRUNCATE_CHARS + 1)
                  + "/" + ((full.length() + RESULT_TRUNCATE_CHARS - 1) / RESULT_TRUNCATE_CHARS)
                  + "] 继续取回：{\"_detail\": " + seq + ", \"offset\": " + end + "}"
                : "\n\n✅ [已读完全文 " + full.length() + " 字符]";
            return segment + note;
        }
    }

    /** 待审批出口：可挂起调用方抛异常走恢复流；其余返回待审批文本（原语义）。 */
    private String awaitApproval(ToolFace face, String toolName, JsonObject args,
                                 String why, boolean suspendOnAsk) {
        LOG.info("Tool {} awaits approval ({})", toolName, why);
        if (suspendOnAsk) {
            throw new PendingApprovalException(toolName, args, why);
        }
        return "工具调用待人工审批（" + why + "）"
            + " — 请改用其他数据源或直接给出结论";
    }

    /** 当前线程守卫的调用证据（旧→新）——复核层（ReviewPolicy）消费。 */
    public java.util.List<ToolLoopGuard.Call> evidence() {
        return guard.get().evidence();
    }

    /** 新 agent 运行开始时重置当前线程的守卫状态（线程局部 = 按 run 隔离）。 */
    public void resetRun() {
        aborted.set(Boolean.FALSE);
        guard.get().reset();
        // 轮次 4 修复 #5（续）：run 结束时中断本 run 弃置的 worker 并回收计数。
        // ThreadLocal 侧无法枚举（worker 是独立线程）——WeakHashMap 登记表全量
        // 中断即可（跨 run 的少量误中断无害：被弃 worker 的结果本就不消费）。
        var stale = ABANDONED.toArray(new Thread[0]);
        for (Thread t : stale) {
            if (t.isAlive()) t.interrupt();
            ABANDONED.remove(t);
        }
        abandonedCount.set(0);
    }
}
