package com.jujin.harness.app.chat.loop;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.program.ProgramExecutor;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramTask;
import java.util.Objects;

/**
 * Loop 的程序轮执行器：反查会话归属后走正常 {@link ChatAgent#chat}。
 *
 * <p>两个接缝便于测试且避免构造环：
 * <ul>
 *   <li>{@link SessionLookup} — 会话归属（userId/account），生产实现走
 *       {@code ChatSessionRepository}，并在执行时才解析 ChatAgent；</li>
 *   <li>{@link ChatInvoker} — 真正调用 ChatAgent，返回 {@link ChatAgent.ChatResponse}。</li>
 * </ul>
 *
 * <p>结果映射：
 * <ul>
 *   <li>会话不存在 → FAILED；</li>
 *   <li>Busy 且已有未决审批（pendingHitl &gt; 0）或 ApprovalResponse → WAITING
 *       （等用户处理后用 loop_update 重新启用，不自动重试）；</li>
 *   <li>Busy 但无未决审批 → SKIPPED（60s 后重试）；</li>
 *   <li>ErrorResponse → FAILED；其余 → SUCCESS。</li>
 * </ul>
 */
public final class LoopProgramExecutor implements ProgramExecutor {

    /** 会话归属（执行轮次使用的身份）。 */
    public record Owner(String userId, String accountId) {}

    /** 会话归属查询；不存在返回 null。 */
    @FunctionalInterface
    public interface SessionLookup {
        Owner find(String sessionId);
    }

    /** ChatAgent 调用的最小接缝（生产实现经 Supplier 延迟取 ChatAgent）。 */
    @FunctionalInterface
    public interface ChatInvoker {
        ChatAgent.ChatResponse chat(Owner owner, ProgramTask task);
    }

    private final SessionLookup sessions;
    private final ChatInvoker invoker;

    public LoopProgramExecutor(SessionLookup sessions, ChatInvoker invoker) {
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.invoker = Objects.requireNonNull(invoker, "invoker");
    }

    @Override
    public ProgramResult execute(ProgramTask task) {
        Owner owner = sessions.find(task.sessionId());
        if (owner == null || owner.userId() == null || owner.userId().isBlank()) {
            return ProgramResult.failed("会话不存在或已删除: " + task.sessionId());
        }
        ChatAgent.ChatResponse response = invoker.chat(owner, task);
        if (response == null) {
            return ProgramResult.failed("chat 没有返回结果");
        }
        return switch (response) {
            case ChatAgent.ChatResponse.BusyResponse busy ->
                busy.pendingHitl() > 0
                    ? ProgramResult.waiting("等待工具审批")
                    : ProgramResult.skipped(busy.text());
            case ChatAgent.ChatResponse.ApprovalResponse approval ->
                ProgramResult.waiting("等待工具审批");
            case ChatAgent.ChatResponse.ErrorResponse error -> ProgramResult.failed(error.text());
            default -> ProgramResult.success(response.text() == null ? "" : response.text());
        };
    }
}
