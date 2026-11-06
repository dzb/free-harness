package com.jujin.harness.chat;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 对话历史管理
 *
 * <p>管理用户的对话会话和消息历史。
 */
public final class ChatMemory {

    private static final Logger LOG = LoggerFactory.getLogger(ChatMemory.class);

    private static final int MAX_MESSAGES_PER_SESSION = 100;

    // userId -> sessionId
    private final Map<String, String> userSessions = new ConcurrentHashMap<>();

    public ChatMemory() { this.persistDir = null; }

    /** @param persistDir 会话落盘目录（容器注入 DataLayout.chatDir()；null = 不落盘） */
    @com.jujin.freeway.ioc.annotation.Inject
    public ChatMemory(@com.jujin.freeway.ioc.annotation.Symbol("${chat.memory.persist:true}") boolean persist,
                      @com.jujin.freeway.ioc.annotation.Inject("appDir") java.nio.file.Path appDir) {
        this.persistDir = persist ? appDir.resolve("users/chat") : null;
    }

    // sessionId -> messages
    private final Map<String, List<ChatMessage>> sessionMessages = new ConcurrentHashMap<>();

    // sessionId -> metadata
    private final Map<String, SessionMetadata> sessionMetadata = new ConcurrentHashMap<>();

    /** 会话落盘目录（users/chat；null = 不落盘——旧构造兼容测试）。 */
    private final java.nio.file.Path persistDir;

    /**
     * 获取或创建用户会话
     */
    public String getOrCreateSession(String userId) {
        // 重启续聊：userId → 最近 sessionId 的映射也落盘（users/chat/{userId}.session）
        if (persistDir != null && !userSessions.containsKey(userId)) {
            Path idx = persistDir.resolve(userId + ".session");
            if (java.nio.file.Files.exists(idx)) {
                try {
                    String prev = java.nio.file.Files.readString(idx).strip();
                    if (!prev.isEmpty() && java.nio.file.Files.exists(
                            persistDir.resolve(prev + ".json"))) {
                        loadIfPersisted(prev);
                        userSessions.put(userId, prev);
                        LOG.info("用户 {} 续接历史会话 {}", userId, prev);
                        return prev;
                    }
                } catch (Exception e) {
                    LOG.warn("会话索引读取失败（新建）: {}", e.getMessage());
                }
            }
        }
        return userSessions.computeIfAbsent(userId, uid -> {
            String sessionId = generateSessionId();
            sessionMetadata.put(sessionId, new SessionMetadata(userId, LocalDateTime.now()));
            sessionMessages.put(sessionId,
                java.util.Collections.synchronizedList(new ArrayList<>()));
            LOG.info("Created new session {} for user {}", sessionId, userId);
            return sessionId;
        });
    }

    /**
     * 添加消息到会话
     */
    public void addMessage(String sessionId, ChatMessage message) {
        loadIfPersisted(sessionId);
        List<ChatMessage> messages = sessionMessages.get(sessionId);
        if (messages == null) {
            LOG.warn("Session {} not found, creating new list", sessionId);
            messages = java.util.Collections.synchronizedList(new ArrayList<>());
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

        persistSession(sessionId, messages);
        // userId → sessionId 索引落盘（重启续聊）
        if (persistDir != null) {
            try {
                String uid = sessionMetadata.get(sessionId) != null
                    ? sessionMetadata.get(sessionId).userId : null;
                if (uid != null)
                    java.nio.file.Files.writeString(persistDir.resolve(uid + ".session"),
                        sessionId, java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception ignored) { }
        }
    }

    // ── 落盘（soloncode 纪律：tmp + ATOMIC_MOVE；先内存后文件，单一写入口=本类）──

    private void persistSession(String sessionId, List<ChatMessage> messages) {
        if (persistDir == null) return;
        try {
            java.nio.file.Files.createDirectories(persistDir);
            var arr = com.jujin.freeway.commons.json.JsonUtils.parseObject("{}").getClass();
            var rows = new java.util.ArrayList<Map<String, Object>>();
            for (ChatMessage m : messages) {
                var row = new java.util.LinkedHashMap<String, Object>();
                row.put("role", m.role().name());
                row.put("content", m.content());
                row.put("timestamp", m.timestamp().toString());
                rows.add(row);
            }
            Path file = persistDir.resolve(sessionId + ".json");
            Path tmp = persistDir.resolve(sessionId + ".json.tmp");
            java.nio.file.Files.writeString(tmp,
                com.jujin.freeway.commons.json.JsonUtils.stringify(rows),
                java.nio.charset.StandardCharsets.UTF_8);
            java.nio.file.Files.move(tmp, file,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            LOG.warn("会话 {} 落盘失败（不影响对话）: {}", sessionId, e.getMessage());
        }
    }

    /** 重启后恢复：会话文件存在且内存未加载 → 读回。 */
    private void loadIfPersisted(String sessionId) {
        if (persistDir == null) return;
        if (sessionMessages.containsKey(sessionId)) return;
        Path file = persistDir.resolve(sessionId + ".json");
        if (!java.nio.file.Files.exists(file)) return;
        try {
            var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(
                java.nio.file.Files.readString(file, java.nio.charset.StandardCharsets.UTF_8));
            var messages = java.util.Collections.synchronizedList(new ArrayList<ChatMessage>());
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                messages.add(new ChatMessage(
                    ChatMessage.Role.valueOf(o.getString("role")),
                    o.getString("content"),
                    java.time.LocalDateTime.parse(o.getString("timestamp"))));
            }
            sessionMessages.put(sessionId, messages);
            LOG.info("会话 {} 从落盘恢复（{} 条消息）", sessionId, messages.size());
        } catch (Exception e) {
            LOG.warn("会话 {} 恢复失败（空会话继续）: {}", sessionId, e.getMessage());
        }
    }

    /**
     * 获取会话消息
     */
    public List<ChatMessage> getMessages(String sessionId) {
        loadIfPersisted(sessionId);
        return sessionMessages.getOrDefault(sessionId, List.of());
    }

    /**
     * 获取最近N条消息
     */
    public List<ChatMessage> getRecentMessages(String sessionId, int count) {
        List<ChatMessage> messages = getMessages(sessionId);
        synchronized (messages) {   // 并发 add 与拷贝遍历竞态防护（审计 F-15 CME）
            int size = messages.size();
            if (size <= count) {
                return new ArrayList<>(messages);
            }
            return new ArrayList<>(messages.subList(size - count, size));
        }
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
