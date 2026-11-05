package com.jujin.harness.data.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * HITL 批量挂起/恢复 — 吸收自 solon-ai `solon-ai-agent/.../intercept/HITLInterceptor.java`
 * 与 `HITLStrategy` 的两个踩坑语义（见评估文档"五·补3"节）：
 *
 * <ol>
 *   <li><b>整批挂起</b>：一批 tool_calls 中有一个需要审批 → 全部标记 pending、
 *       零执行（部分执行会造成不可回滚副作用）</li>
 *   <li><b>复用原 call id</b>：恢复执行时沿用原 assistant 消息的 tool_call id——
 *       重新生成 id 会导致决策与调用失配（callId 漂移）</li>
 * </ol>
 *
 * <p>本类是无状态纯函数：输入一批待执行调用 + 已知决策，输出三类结果
 * （立即执行 / 等待审批 / 拒绝）。挂起→恢复→再执行的循环由调用方（cortex）持有状态；
 * 本类保证：只有 {@link BatchOutcome#approved()} 里的调用才会被执行，且 id 与原调用一致。</p>
 */
public final class HitlBatchGate {

    public enum Action { EXECUTE, ASK, DENY }

    /** 待执行的调用（id 由调用方生成并保持稳定——恢复时必须复用）。 */
    public record PendingCall(String callId, String toolName, Map<String, Object> args) {}

    /** 单个调用的门禁结果。 */
    public record GatedCall(PendingCall call, Action action, String ruleName, String reason) {}

    /** 批量门禁结果。 */
    public record BatchOutcome(
        List<GatedCall> gated,
        /** action=EXECUTE 的子集（id 顺序与输入一致）——调用方只执行这些。 */
        List<PendingCall> approved,
        /** action=ASK 的子集——调用方持久化后把控制权交还 UI。 */
        List<PendingCall> awaitingApproval,
        /** action=DENY 的子集——调用方直接以拒绝结果回填 LLM。 */
        List<PendingCall> denied) {}

    /**
     * 对一批调用做门禁预检。
     *
     * @param calls 本批待执行的调用（id 稳定，恢复时复用）
     * @param decisions 预决策表（如 UI 已批准的 callId → ALLOW）；命中即跳过引擎
     * @param engine 权限引擎（无命中的调用走 defaultDecision）
     * @param defaultDecision 引擎无规则命中时的缺省行为（建议 ASK——fail-closed）
     */
    public BatchOutcome gate(List<PendingCall> calls,
                             Map<String, PermissionEngine.Decision> decisions,
                             PermissionEngine engine,
                             PermissionEngine.Decision defaultDecision) {
        var gated = new ArrayList<GatedCall>();
        for (var c : calls) {
            // 1. 预决策优先（UI 已批准 / 已拒绝）——不重复弹窗
            var pre = decisions != null ? decisions.get(c.callId()) : null;
            if (pre == PermissionEngine.Decision.ALLOW) {
                gated.add(new GatedCall(c, Action.EXECUTE, "预决策", null));
                continue;
            }
            if (pre == PermissionEngine.Decision.DENY) {
                gated.add(new GatedCall(c, Action.DENY, "预决策", null));
                continue;
            }
            // 2. 权限引擎评估
            var d = engine.evaluate(c.toolName(), c.args(), null);
            switch (d.decision()) {
                case ALLOW -> gated.add(new GatedCall(c, Action.EXECUTE, d.ruleName(), d.reason()));
                case DENY -> gated.add(new GatedCall(c, Action.DENY, d.ruleName(), d.reason()));
                case ASK -> gated.add(new GatedCall(c, Action.ASK, d.ruleName(), d.reason()));
            }
        }

        var approved = new ArrayList<PendingCall>();
        var awaiting = new ArrayList<PendingCall>();
        var denied = new ArrayList<PendingCall>();
        for (var g : gated) {
            switch (g.action()) {
                case EXECUTE -> approved.add(g.call());
                case ASK -> awaiting.add(g.call());
                case DENY -> denied.add(g.call());
            }
        }
        return new BatchOutcome(List.copyOf(gated), List.copyOf(approved),
            List.copyOf(awaiting), List.copyOf(denied));
    }

    /**
     * 语义断言：本批是否需要挂起（有一个 ASK 即整批挂起——零执行）。
     * 挂起时调用方把 pending 状态（含全部 callId）持久化，UI 审批后把每个
     * callId 的决策写入 decisions 表并**复用原 callId** 重新 gate——此时
     * awaiting 的调用会带 ALLOW 预决策放行，与首批已 EXECUTE 的调用保持 id 连续。
     */
    public static boolean needsSuspension(BatchOutcome out) {
        return !out.awaitingApproval().isEmpty();
    }

    /** 挂起批次的 pending 快照（供持久化；恢复时原样回灌 decisions 表）。 */
    public static Map<String, PermissionEngine.Decision> pendingSnapshot(BatchOutcome out) {
        var m = new LinkedHashMap<String, PermissionEngine.Decision>();
        for (var c : out.awaitingApproval()) m.put(c.callId(), PermissionEngine.Decision.ASK);
        return m;
    }
}
