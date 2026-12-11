package com.jujin.harness.app.chat.session;

import com.jujin.harness.app.chat.ChatMessage;
import com.jujin.harness.app.chat.ChatSessionStore;
import java.util.List;

/**
 * ChatSessionStore 的会话存储端口。
 *
 * <p>ChatAgent 只依赖这个接口；SQLite/文件实现仍在 ChatSessionStore。当前返回的
 * AddResult/TruncateResult/SessionInfo 暂时复用 ChatSessionStore 的记录，后续可
 * 平移到本接口，避免一次性改动所有测试与 handler。
 */
public interface ChatSessionRepository {
    String getOrCreateSession(String userId, String accountId);

    String createSession(String userId, String accountId);

    String useSession(String userId, String accountId, String sessionId);

    String currentSessionId(String userId, String accountId);

    List<ChatSessionStore.SessionInfo> getUserSessions(String userId, String accountId);

    String sessionAccount(String sessionId);

    String userIdOf(String sessionId);

    boolean rename(String userId, String sessionId, String title);

    void clearSession(String sessionId);

    List<ChatMessage> getMessages(String sessionId);

    ChatSessionStore.AddResult addMessageWithResult(String sessionId, ChatMessage message);

    ChatSessionStore.AddResult addMessageWithResult(String sessionId, ChatMessage message,
                                                    boolean rollbackOnFailure);

    ChatSessionStore.TruncateResult truncateFromWithResult(String sessionId, int index);

    int bumpTurn(String sessionId);

    void noteAttachments(String sessionId, List<String> attachmentIds);

    List<String> recentAttachments(String sessionId);

    int attachmentsTurnsSince(String sessionId);

    String currentReminder(String sessionId);

    void noteReminder(String sessionId, String reminder);

    String memorySnapshot(String sessionId);

    void noteMemorySnapshot(String sessionId, String snapshot);
}
