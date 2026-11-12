package com.jujin.harness.chat;

import java.nio.file.Files;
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
 * 对话会话存储 — 原始对话流（sess_*.json 落盘 + 内存滚动窗口）。
 *
 * <p>与 agent 长期记忆（data/memory/MemoryStore，沉淀认知）语义不同类：
 * 这里存的是逐条消息历史，2026-11-07 审计后由 ChatMemory 更名以免
 * "memory" 一词三义（另两义：MemoryStore / DiagnosisMemory）。
 */
public final class ChatSessionStore {

    private static final Logger LOG = LoggerFactory.getLogger(ChatSessionStore.class);

    private static final int MAX_MESSAGES_PER_SESSION = 100;

    // userId -> sessionId
    private final Map<String, String> userSessions = new ConcurrentHashMap<>();

    public ChatSessionStore() { this.persistDir = null; }

    /** @param persist 会话是否落盘（DataLayout.sessionsDir()；false = 不落盘） */
    @com.jujin.freeway.ioc.annotation.Inject
    public ChatSessionStore(@com.jujin.freeway.ioc.annotation.Symbol("${chat.session.persist:true}") boolean persist) {
        // 2026-11-07 布局：原硬编码 appDir/users/chat 与 DataLayout 分裂（chat/ 永远是空目录）
        this.persistDir = persist ? com.jujin.harness.market.DataLayout.sessionsDir() : null;
    }

    // sessionId -> messages
    private final Map<String, List<ChatMessage>> sessionMessages = new ConcurrentHashMap<>();

    // sessionId -> metadata
    private final Map<String, SessionMetadata> sessionMetadata = new ConcurrentHashMap<>();

    /** 会话落盘目录（sessions/；null = 不落盘——测试用）。 */
    private final java.nio.file.Path persistDir;

    /**
     * 获取或创建用户会话
     */
    public String getOrCreateSession(String userId) {
        // 重启续聊：userId → 最近 sessionId 的映射也落盘（sessions/{userId}.session）
        if (persistDir != null && !userSessions.containsKey(userId)) {
            Path idx = persistDir.resolve(safeName(userId) + ".session");
            if (java.nio.file.Files.exists(idx)) {
                try {
                    String prev = java.nio.file.Files.readString(idx).strip();
                    if (!prev.isEmpty() && java.nio.file.Files.exists(
                            persistDir.resolve(safeName(prev) + ".json"))) {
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
                    java.nio.file.Files.writeString(persistDir.resolve(safeName(uid) + ".session"),
                        safeName(sessionId), java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception ignored) { }
        }
    }

    // ── 落盘（AtomicWrite 原子替换；先内存后文件，单一写入口=本类）──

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
            Path file = persistDir.resolve(safeName(sessionId) + ".json");
            com.jujin.harness.market.AtomicWrite.write(file,
                com.jujin.freeway.commons.json.JsonUtils.stringify(rows));
        } catch (Exception e) {
            LOG.warn("会话 {} 落盘失败（不影响对话）: {}", sessionId, e.getMessage());
        }
    }

    /** 重启后恢复：会话文件存在且内存未加载 → 读回。 */
    private void loadIfPersisted(String sessionId) {
        if (persistDir == null) return;
        if (sessionMessages.containsKey(sessionId)) return;
        Path file = persistDir.resolve(safeName(sessionId) + ".json");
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
    // ── 巩固配套（memory-design §3 M2：SessionConsolidator 持久层）──────────

    /** 会话归属用户（未知返回 null）。 */
    public String userIdOf(String sessionId) {
        var md = sessionMetadata.get(sessionId);
        if (md != null) return md.userId;
        // 重启后 metadata 空：从 userId 索引反查
        if (persistDir != null) {
            for (var idx : listDirSafe()) {
                if (idx.endsWith(".session")) {
                    try {
                        String sid = java.nio.file.Files.readString(idx).strip();
                        if (sid.equals(sessionId)) {
                            String name = idx.getFileName().toString();
                            return name.substring(0, name.length() - ".session".length());
                        }
                    } catch (Exception ignored) { }
                }
            }
        }
        return null;
    }

    /** 全部已知会话 id（内存 ∪ 落盘文件）。 */
    public List<String> allSessionIds() {
        var ids = new java.util.LinkedHashSet<>(sessionMessages.keySet());
        if (persistDir != null) {
            for (var f : listDirSafe()) {
                String name = f.getFileName().toString();
                if (name.startsWith("sess_") && name.endsWith(".json"))
                    ids.add(name.substring("sess_".length(), name.length() - ".json".length()));
            }
        }
        return List.copyOf(ids);
    }

    private List<java.nio.file.Path> listDirSafe() {
        if (persistDir == null) return List.of();
        try (var stream = java.nio.file.Files.list(persistDir)) {
            return stream.toList();
        } catch (Exception e) { return List.of(); }
    }

    // ── 巩固水位线（memory-design §3 M2 审计修正）：sidecar 记录末次已提炼消息的
    //    时间戳——重启续聊复用 sid 后只提炼水位之后的新消息，不再丢内容。
    //    persist=false 模式用内存 map 兜底（否则闲置扫荡每天重复烧 LLM，审计 P2-8）。

    private final java.util.concurrent.ConcurrentHashMap<String, String> memoryWatermarks
        = new java.util.concurrent.ConcurrentHashMap<>();

    /** 水位线（末次已提炼消息时间戳 ISO 字符串；null = 从未提炼）。 */
    public String digestedWatermark(String sessionId) {
        String mem = memoryWatermarks.get(sessionId);
        if (mem != null) return mem;
        if (persistDir == null) return null;
        try {
            Path f = persistDir.resolve(safeName(sessionId) + ".digested");
            return Files.exists(f) ? Files.readString(f).strip() : null;
        } catch (Exception e) {
            LOG.warn("水位线读取失败 {}: {}", sessionId, e.getMessage());
            return null;
        }
    }

    /** 推进水位线。 */
    public void markDigested(String sessionId, String watermark) {
        memoryWatermarks.put(sessionId, watermark);
        if (persistDir == null) return;
        try {
            Files.writeString(persistDir.resolve(safeName(sessionId) + ".digested"), watermark);
        } catch (Exception e) {
            LOG.warn("digested 标记失败 {}: {}", sessionId, e.getMessage());
        }
    }

    /** 兼容保留：sidecar/水位存在即视为已提炼过（布尔视图）。 */
    public boolean isDigested(String sessionId) {
        return digestedWatermark(sessionId) != null;
    }

    public void clearSession(String sessionId) {
        sessionMessages.remove(sessionId);
        sessionMetadata.remove(sessionId);

        // 从 userSessions 中移除，并删掉它对应的 userId 索引文件
        userSessions.entrySet().removeIf(e -> {
            if (!e.getValue().equals(sessionId)) return false;
            deleteQuietly(persistDir == null ? null : persistDir.resolve(safeName(e.getKey()) + ".session"));
            return true;
        });
        // 删会话文件本身 + 水位线 sidecar（不删 = 重启复活/孤儿堆积）
        memoryWatermarks.remove(sessionId);
        if (persistDir != null) {
            deleteQuietly(persistDir.resolve(safeName(sessionId) + ".json"));
            deleteQuietly(persistDir.resolve(safeName(sessionId) + ".digested"));
        }

        LOG.info("Cleared session {}", sessionId);
    }

    /**
     * userId/sessionId 直接参与文件名拼接（sessions/{id}.json）——入口守卫。
     * sessionId 由本类生成（UUID 十六进制），userId 来自 HTTP，两者都必须过白名单。
     */
    static String safeName(String id) {
        if (!com.jujin.harness.market.DataUtils.isSafeId(id)) {
            throw new IllegalArgumentException("非法标识（须匹配 [A-Za-z0-9._-]{1,64}）: " + id);
        }
        return id;
    }

    private static void deleteQuietly(Path p) {
        if (p == null) return;
        try { Files.deleteIfExists(p); } catch (Exception e) { LOG.debug("delete {} failed: {}", p, e.getMessage()); }
    }

    /**
     * 获取用户的所有会话
     */
    /** 该用户当前活动会话 id（无则 null）。 */
    public String currentSessionId(String userId) {
        return userSessions.get(userId);
    }

    public List<SessionInfo> getUserSessions(String userId) {
        var sessions = new ArrayList<SessionInfo>();

        // 1) 内存态（本次进程内活跃的会话）
        String currentSessionId = userSessions.get(userId);
        if (currentSessionId != null) {
            SessionMetadata metadata = sessionMetadata.get(currentSessionId);
            List<ChatMessage> messages = sessionMessages.get(currentSessionId);
            if (metadata != null && messages != null) {
                sessions.add(new SessionInfo(currentSessionId, metadata.userId,
                    metadata.createdAt, metadata.lastActiveAt, messages.size()));
            }
        }

        // 2) 磁盘态（重启后内存空 — 扫 sessions/*.json 认领该用户的会话）
        if (persistDir != null && Files.isDirectory(persistDir)) {
            Path idxPath = persistDir.resolve(safeName(userId) + ".session");
            String pointed = null;
            if (Files.exists(idxPath)) {
                try { pointed = Files.readString(idxPath).strip(); } catch (Exception ignored) { }
            }
            try (var files = Files.list(persistDir)) {
                for (Path f : files.toList()) {
                    String name = f.getFileName().toString();
                    if (!name.endsWith(".json")) continue;
                    String sid = name.substring(0, name.length() - 5);
                    // 只认当前索引指向的会话（历史 orphan 会话归「清空」语义处理）
                    if (pointed == null || !sid.equals(pointed)) continue;
                    if (sessions.stream().anyMatch(x -> x.sessionId().equals(sid))) continue;
                    List<ChatMessage> msgs = getMessages(sid);
                    var m = sessionMetadata.get(sid);
                    var created = m != null ? m.createdAt : java.time.LocalDateTime.now();
                    var last = m != null ? m.lastActiveAt : ioLastModified(f);
                    sessions.add(new SessionInfo(sid, userId, created, last, msgs.size()));
                }
            } catch (Exception e) {
                LOG.warn("列会话失败: {}", e.getMessage());
            }
        }
        return sessions;
    }

    private static java.time.LocalDateTime ioLastModified(Path f) {
        try {
            return java.time.LocalDateTime.ofInstant(
                Files.getLastModifiedTime(f).toInstant(), java.time.ZoneId.systemDefault());
        } catch (Exception e) {
            return java.time.LocalDateTime.now();
        }
    }

    /**
     * 清理过期会话（超过24小时未活跃）
     */

    /**
     * 生成会话ID
     */
    private String generateSessionId() {
        return "sess_" + UUID.randomUUID().toString().replace("-", "");   // 完整 32 位（防截断碰撞旧 sidecar）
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
