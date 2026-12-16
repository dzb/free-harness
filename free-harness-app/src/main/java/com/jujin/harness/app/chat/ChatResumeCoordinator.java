package com.jujin.harness.app.chat;

import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.app.chat.session.ChatSessionRepository;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 审批续跑的会话/审批/journal 生命周期（B3c）。
 *
 * <p>从 {@link ChatAgent} 抽出的入口编排：占会话运行、开旁路 journal、记录决策与审计、
 * duplicate/complete/degraded/审批卡分支、收尾与队列唤醒。**引擎续跑**仍由
 * ChatAgent 经 {@link ResumeEngine} 回调（AgentRunner.resume、工具/预算/链式挂起/错误映射），
 * 本类不碰引擎内部。
 *
 * <p>响应文案、journal 行为、审计与 queue 唤醒与抽取前一致。
 */
public final class ChatResumeCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(ChatResumeCoordinator.class);

    /** 引擎续跑回调：本批已齐备且非降级时才调用。 */
    @FunctionalInterface
    public interface ResumeEngine {
        ChatAgent.ChatResponse resume(ChatHitlStore.Pending complete,
                                      ApprovalDecision decision,
                                      ChatAgent.ChatListener listener);
    }

    private final ChatApprovalService approvals;
    private final ChatJournalService journals;
    private final ChatRunCoordinator coordinator;
    private final ChatSessionRepository sessions;
    private final String defaultUserId;
    private final Function<ChatHitlStore.Pending, ChatAgent.ChatResponse> approvalCards;
    private final BiConsumer<String, ChatAgent.ChatResponse> rememberAssistant;
    private final Consumer<String> afterCompletion;
    private final ResumeEngine engine;

    public ChatResumeCoordinator(ChatApprovalService approvals, ChatJournalService journals,
                                 ChatRunCoordinator coordinator, ChatSessionRepository sessions,
                                 String defaultUserId,
                                 Function<ChatHitlStore.Pending, ChatAgent.ChatResponse> approvalCards,
                                 BiConsumer<String, ChatAgent.ChatResponse> rememberAssistant,
                                 Consumer<String> afterCompletion,
                                 ResumeEngine engine) {
        this.approvals = approvals;
        this.journals = journals;
        this.coordinator = coordinator;
        this.sessions = sessions;
        this.defaultUserId = defaultUserId;
        this.approvalCards = approvalCards;
        this.rememberAssistant = rememberAssistant;
        this.afterCompletion = afterCompletion;
        this.engine = engine;
    }

    /**
     * 审批恢复入口：逐张卡片提交决策；本批全部决策齐备后才真正续跑（零执行 → 全批执行）。
     *
     * @param sessionId 调用方所在会话；必须与挂起批次归属一致（防跨会话批准）
     * @return null = 卡不存在/过期/跨会话；否则为响应（忙/审批卡/续跑结果）
     */
    public ChatAgent.ChatResponse resume(String toolCallId, ApprovalDecision decision,
                                         String sessionId, ChatAgent.ChatListener listener) {
        var peek = approvals.get(toolCallId);
        if (peek == null) return null;
        if (sessionId == null || !sessionId.equals(peek.sessionId())) return null;
        var run = coordinator.tryAcquire(peek.sessionId());
        if (run == null) {
            return ChatAgent.ChatResponse.busy(peek.sessionId(), peek.undecided().size(),
                "会话正在处理另一条消息，请稍候再审批。");
        }
        coordinator.setCurrent(run);
        ChatRunJournal journal = null;
        try {
            run.bind(Thread.currentThread());
            // 续跑也是生成中的一轮：崩溃时靠旁路日志恢复已流出的部分回答。
            String resumeUser = sessions.userIdOf(peek.sessionId());
            journal = journals.start(peek.sessionId(),
                resumeUser == null ? defaultUserId : resumeUser, "[审批恢复]");
            listener = journals.wrap(journal, listener);
            var response = admitted(toolCallId, decision, sessionId, listener);
            if (response instanceof ChatAgent.ChatResponse.ApprovalResponse) {
                run.markSuspended();
            }
            return response;
        } finally {
            journals.finish(journal, sessionId, run.lastAppendPersisted(), run.suspended());
            Thread.interrupted();
            coordinator.clearCurrent();
            run.close();
            // 挂起期间可能已受理排队消息；最后一张审批卡续跑结束后再启动，
            // 还有未决批次时 afterCompletion 自己会拒绝。
            afterCompletion.accept(peek.sessionId());
        }
    }

    private ChatAgent.ChatResponse admitted(String toolCallId, ApprovalDecision decision,
                                            String sessionId, ChatAgent.ChatListener listener) {
        // 审计归属必须是决策前的会话/运行绑定（decision 后 complete 批次已移出内存）
        var auditUser = sessions.userIdOf(sessionId);
        var beforeDecision = approvals.get(toolCallId);
        var auditAccount = accountOfRun(beforeDecision != null ? beforeDecision.run() : null);
        var result = approvals.decide(sessionId, toolCallId, decision, auditUser, auditAccount);
        if (result == null) return null;   // 不存在/过期/跨会话
        var pending = result.pending();

        if (result.duplicate()) {
            if (!result.complete()) return approvalCards.apply(pending);
            return ChatAgent.ChatResponse.text("该审批已提交，正在恢复对话。");
        }

        if (!result.complete()) {
            // 并发决策竞态：另一请求可能已补齐本批并移出；这时不能再展示已失效的卡。
            if (approvals.getBatch(pending.batchId()) == null) {
                return ChatAgent.ChatResponse.text("该审批已由另一请求完成，正在恢复对话。");
            }
            LOG.info("HITL decision recorded: {} (session {}) — {} card(s) remaining",
                toolCallId, sessionId, pending.undecided().size());
            return approvalCards.apply(pending);
        }

        // 重启恢复的降级态（suspension/run 不可安全序列化）——明确告知而非 NPE
        if (pending.degraded()) {
            var first = pending.calls().isEmpty() ? null : pending.calls().get(0);
            var degraded = ChatAgent.ChatResponse.text(
                "⛔ 审批单因服务重启丢失了执行上下文，无法恢复。请重新发起请求"
                    + (first != null ? "（原工具：" + first.toolName()
                        + "，参数：" + first.toolArgsJson() + "）" : ""));
            rememberAssistant.accept(pending.sessionId(), degraded);
            return degraded;
        }

        return engine.resume(pending, decision, listener);
    }

    private static String accountOfRun(Map<String, Object> run) {
        return run != null && run.get("account") instanceof String a && !a.isBlank()
            ? a : null;
    }
}
