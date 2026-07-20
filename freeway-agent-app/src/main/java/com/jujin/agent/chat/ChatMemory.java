package com.jujin.agent.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 对话历史管理
 *
 * <p>管理用户的对话会话和消息历史。
 */
public final class ChatMemory {

    private static final Logger LOG = LoggerFactory.getLogger(ChatMemory.class);

    private static final int MAX_MESSAGES_PER_SESSION = 100;
    private static final int MAX_SESSIONS = 1000;

    // userId -> sessionId
    private final Map<String, String> userSessions = new ConcurrentHashMap<>();

    // sessionId -> messages
    private final Map<String, List<ChatMessage>> sessionMessages = new ConcurrentHashMap<>();

    // sessionId -> metadata
    private final Map<String, SessionMetadata> sessionMetadata = new ConcurrentHashMap<>();

    /**
     * 获取或创建用户会话
     */
    public String getOrCreateSession(String userId) {
        return userSessions.computeIfAbsent(userId, uid -> {
            String sessionId = generateSessionId();
            sessionMetadata.put(sessionId, new SessionMetadata(userId, LocalDateTime.now()));
            sessionMessages.put(sessionId, new ArrayList<>());
            LOG.info("Created new session {} for user {}", sessionId, userId);
            return sessionId;
        });
    }

    /**
     * 添加消息到会话
     */
    public void addMessage(String sessionId, ChatMessage message) {
        List<ChatMessage> messages = sessionMessages.get(sessionId);
        if (messages == null) {
            LOG.warn("Session {} not found, creating new list", sessionId);
            messages = new ArrayList<>();
            sessionMessages.put(sessionId, messages);
        }

        messages.add(message);

        // 限制消息数量
        if (messages.size() > MAX_MESSAGES_PER_SESSION) {
            messages.remove(0);
        }

        // 更新最后活跃时间
        SessionMetadata metadata = sessionMetadata.get(sessionId);
        if (metadata != null) {
            metadata.lastActiveAt = LocalDateTime.now();
        }
    }

    /**
     * 获取会话消息
     */
    public List<ChatMessage> getMessages(String sessionId) {
        return sessionMessages.getOrDefault(sessionId, List.of());
    }

    /**
     * 获取最近N条消息
     */
    public List<ChatMessage> getRecentMessages(String sessionId, int count) {
        List<ChatMessage> messages = getMessages(sessionId);
        int size = messages.size();
        if (size <= count) {
            return new ArrayList<>(messages);
        }
        return new ArrayList<>(messages.subList(size - count, size));
    }

    /**
     * 清空会话历史
     */
    public void clearSession(String sessionId) {
        sessionMessages.remove(sessionId);
        sessionMetadata.remove(sessionId);

        // 从userSessions中移除
        userSessions.values().removeIf(sid -> sid.equals(sessionId));

        LOG.info("Cleared session {}", sessionId);
    }

    /**
     * 获取用户的所有会话
     */
    public List<SessionInfo> getUserSessions(String userId) {
        List<SessionInfo> sessions = new ArrayList<>();

        String currentSessionId = userSessions.get(userId);
        if (currentSessionId != null) {
            SessionMetadata metadata = sessionMetadata.get(currentSessionId);
            List<ChatMessage> messages = sessionMessages.get(currentSessionId);

            if (metadata != null && messages != null) {
                sessions.add(new SessionInfo(
                    currentSessionId,
                    metadata.userId,
                    metadata.createdAt,
                    metadata.lastActiveAt,
                    messages.size()
                ));
            }
        }

        return sessions;
    }

    /**
     * 清理过期会话（超过24小时未活跃）
     */
    public void cleanupExpiredSessions() {
        LocalDateTime cutoff = LocalDateTime.now().minusHours(24);

        List<String> expiredSessions = new ArrayList<>();

        for (Map.Entry<String, SessionMetadata> entry : sessionMetadata.entrySet()) {
            if (entry.getValue().lastActiveAt.isBefore(cutoff)) {
                expiredSessions.add(entry.getKey());
            }
        }

        for (String sessionId : expiredSessions) {
            clearSession(sessionId);
        }

        if (!expiredSessions.isEmpty()) {
            LOG.info("Cleaned up {} expired sessions", expiredSessions.size());
        }
    }

    /**
     * 生成会话ID
     */
    private String generateSessionId() {
        return "sess_" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * 会话元数据
     */
    private static class SessionMetadata {
        final String userId;
        final LocalDateTime createdAt;
        LocalDateTime lastActiveAt;

        SessionMetadata(String userId, LocalDateTime createdAt) {
            this.userId = userId;
            this.createdAt = createdAt;
            this.lastActiveAt = createdAt;
        }
    }

    /**
     * 会话信息
     */
    public record SessionInfo(
        String sessionId,
        String userId,
        LocalDateTime createdAt,
        LocalDateTime lastActiveAt,
        int messageCount
    ) {}
}
