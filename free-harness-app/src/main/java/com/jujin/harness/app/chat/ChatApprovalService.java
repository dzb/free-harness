package com.jujin.harness.app.chat;

import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.approval.ApprovalScope;
import com.jujin.harness.agent.runner.AgentRunner;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话审批服务（B3a）：HITL 挂起单 + 审批模式/记忆 + 决策审计的独立对象。
 *
 * <p>从 {@link ChatAgent} 抽出的审批侧状态；续跑引擎编排、journal、SSE 仍留在
 * ChatAgent。行为与抽取前一致：批挂起（同会话旧批作废）、逐卡决策、齐备后原子移除、
 * 跨会话/过期/重复决策的返回语义、审计事件（batch_open/decision/batch_complete，
 * 重复决策不重复写审计）。
 */
public final class ChatApprovalService {

    private final ChatHitlStore hitl;
    private final ApprovalAudit audit;
    /** 会话级审批上下文：模式 + 「总是允许」记忆。重启丢失（宁可多问一次）。 */
    private final ConcurrentHashMap<String, ApprovalScope> scopes = new ConcurrentHashMap<>();

    public ChatApprovalService() {
        this(new ChatHitlStore(), new ApprovalAudit());
    }

    /** 测试/嵌入用：注入挂起单存储与审计账本。 */
    ChatApprovalService(ChatHitlStore hitl, ApprovalAudit audit) {
        this.hitl = hitl;
        this.audit = audit;
    }

    /** 会话级审批上下文（模式 + 总是允许记忆）；空白会话共用 {@code __default}。 */
    public ApprovalScope scope(String sessionId) {
        String key = sessionId == null || sessionId.isBlank() ? "__default" : sessionId;
        return scopes.computeIfAbsent(key, k -> ApprovalScope.ask());
    }

    public ApprovalMode mode(String sessionId) {
        return scope(sessionId).mode();
    }

    public void setMode(String sessionId, ApprovalMode mode) {
        scope(sessionId).setMode(mode);
    }

    /** 会话的挂起批次（已过期批次在这里被清理）。 */
    public List<ChatHitlStore.Pending> pending(String sessionId) {
        return hitl.list(sessionId);
    }

    /** 待决策卡片总数（status/busy 判定）。 */
    public int pendingCards(String sessionId) {
        return hitl.list(sessionId).stream().mapToInt(p -> p.undecided().size()).sum();
    }

    /** 按 callId 查所属批次；不存在/过期返回 null。 */
    public ChatHitlStore.Pending get(String toolCallId) {
        return hitl.get(toolCallId);
    }

    public ChatHitlStore.Pending getBatch(String batchId) {
        return hitl.getBatch(batchId);
    }

    /**
     * 把一次引擎挂起登记为审批批次（同会话旧批次作废）并写 batch_open 审计。
     *
     * @param run 运行绑定（{@link ChatRunState#serialize} 后随挂起单落盘）
     */
    public ChatHitlStore.Pending register(String sessionId, AgentRunner.Suspended suspended,
                                          Map<String, Object> run, String user, String account) {
        String batchId = "b-" + UUID.randomUUID().toString()
            .replace("-", "").substring(0, 16);
        var calls = suspended.pendingApprovals.stream()
            .map(p -> new ChatHitlStore.Call(p.callId(), p.toolName(), p.argsJson(),
                p.reason(), p.readOnly(), p.alwaysAsk()))
            .toList();
        var pending = new ChatHitlStore.Pending(sessionId, batchId, calls, Map.of(), suspended,
            ChatRunState.serialize(run), Instant.now().toString());
        hitl.put(pending);
        audit.batchOpen(sessionId, user, account, pending);
        return pending;
    }

    /**
     * 记录一张卡的决策；非重复决策写 decision 审计，本批齐备时写 batch_complete。
     *
     * @return null = 卡不存在/会话不匹配/已过期；duplicate = 重复提交（幂等）
     */
    public ChatHitlStore.DecisionResult decide(String sessionId, String toolCallId,
                                               ApprovalDecision decision,
                                               String user, String account) {
        var result = hitl.decide(sessionId, toolCallId, decision);
        if (result == null) return null;
        var pending = result.pending();
        if (!result.duplicate()) {
            var call = pending.call(toolCallId);
            if (call != null) {
                audit.decision(pending.sessionId(), user, account, pending, call, decision,
                    pending.degraded());
            }
            if (result.complete()) {
                audit.batchComplete(pending.sessionId(), user, account, pending);
            }
        }
        return result;
    }

    /** 删除某会话的全部挂起批次与审批上下文（清空/删除会话时）。 */
    public void removeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        hitl.removeSession(sessionId);
        scopes.remove(sessionId);
    }
}
