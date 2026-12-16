package com.jujin.harness.app.chat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import com.jujin.harness.app.chat.session.ChatSessionRepository;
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
public final class ChatSessionStore implements ChatSessionRepository {

    private static final Logger LOG = LoggerFactory.getLogger(ChatSessionStore.class);

    private static final int MAX_MESSAGES_PER_SESSION = 100;

    /** 会话文件 v2 格式标识（v1 = 裸消息数组，无 schema 键）。 */
    static final String SCHEMA_V2 = "chat.v2";
    /** 账户级会话：缺省账户与单用户旧索引兼容。 */
    public static final String DEFAULT_ACCOUNT = "default";

    // userId\0accountId -> sessionId（账户级当前会话）
    private final Map<String, String> userSessions = new ConcurrentHashMap<>();

    private static String accountOf(String accountId) {
        return accountId == null || accountId.isBlank() ? DEFAULT_ACCOUNT : accountId.strip();
    }

    private static String sessionKey(String userId, String accountId) {
        return userId + "\u0000" + accountOf(accountId);
    }

    public ChatSessionStore() { this.persistDir = null; }

    /** @param persist 会话是否落盘（DataLayout.sessionsDir()；false = 不落盘） */
    @com.jujin.freeway.ioc.annotation.Inject
    public ChatSessionStore(@com.jujin.freeway.ioc.annotation.Symbol("${chat.session.persist:true}") boolean persist) {
        // 2026-11-07 布局：原硬编码 appDir/users/chat 与 DataLayout 分裂（chat/ 永远是空目录）
        this.persistDir = persist ? com.jujin.harness.kernel.DataLayout.sessionsDir() : null;
    }

    // sessionId -> messages
    private final Map<String, List<ChatMessage>> sessionMessages = new ConcurrentHashMap<>();

    // sessionId -> metadata
    private final Map<String, SessionMetadata> sessionMetadata = new ConcurrentHashMap<>();
    private final java.util.Set<String> metaWriteFailed =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 会话落盘目录（sessions/；null = 不落盘——测试用）。 */
    private final java.nio.file.Path persistDir;

    /**
     * 获取或创建用户会话
     */
    public String getOrCreateSession(String userId) {
        return getOrCreateSession(userId, DEFAULT_ACCOUNT);
    }

    /** 账户级当前会话：不同账号不共用 userId 的当前会话。 */
    public String getOrCreateSession(String userId, String accountId) {
        String account = accountOf(accountId);
        String key = sessionKey(userId, account);
        // 重启续聊：账户级索引优先；默认账户兼容旧 userId.session 索引
        if (persistDir != null && !userSessions.containsKey(key)) {
            Path idx = indexPath(userId, account);
            if (!java.nio.file.Files.exists(idx) && DEFAULT_ACCOUNT.equals(account)) {
                idx = legacyIndexPath(userId);
            }
            if (java.nio.file.Files.exists(idx)) {
                try {
                    String prev = java.nio.file.Files.readString(idx).strip();
                    if (!prev.isEmpty() && java.nio.file.Files.exists(
                            persistDir.resolve(safeName(prev) + ".json"))) {
                        loadIfPersisted(prev);
                        loadMetadataIfPersisted(prev);
                        var prevMd = sessionMetadata.get(prev);
                        String prevAccount = prevMd != null ? accountOf(prevMd.accountId)
                            : DEFAULT_ACCOUNT;
                        if (account.equals(prevAccount)) {
                            userSessions.put(key, prev);
                            LOG.info("用户 {} 账户 {} 续接历史会话 {}", userId, account, prev);
                            return prev;
                        }
                    }
                } catch (Exception e) {
                    LOG.warn("会话索引读取失败（新建）: {}", e.getMessage());
                }
            }
        }
        return userSessions.computeIfAbsent(key, k -> {
            String sessionId = generateSessionId();
            sessionMetadata.put(sessionId, new SessionMetadata(userId, account,
                com.jujin.harness.market.TimeUtils.nowCnDateTime()));
            sessionMessages.put(sessionId,
                java.util.Collections.synchronizedList(new ArrayList<>()));
            if (persistDir != null) {
                persistSession(sessionId, sessionMessages.get(sessionId));
                writeIndex(userId, account, sessionId);
            }
            LOG.info("Created new session {} for user {} account {}", sessionId, userId, account);
            return sessionId;
        });
    }

    /**
     * 显式新建会话并切为该用户当前会话（多会话切换器）。
     */
    public String createSession(String userId) {
        return createSession(userId, DEFAULT_ACCOUNT);
    }

    public String createSession(String userId, String accountId) {
        safeName(userId);
        String account = accountOf(accountId);
        safeName(account);
        String sessionId = generateSessionId();
        sessionMetadata.put(sessionId, new SessionMetadata(userId, account,
            com.jujin.harness.market.TimeUtils.nowCnDateTime()));
        sessionMessages.put(sessionId,
            java.util.Collections.synchronizedList(new ArrayList<>()));
        userSessions.put(sessionKey(userId, account), sessionId);
        if (persistDir != null) {
            persistSession(sessionId, sessionMessages.get(sessionId));
            writeIndex(userId, account, sessionId);
        }
        LOG.info("Created new session {} for user {} account {} (explicit)", sessionId, userId, account);
        return sessionId;
    }

    /**
     * 切换用户当前会话（多会话切换器）。归属校验：元数据/反向索引一致才认领
     * （防跨用户读写他人会话）；无归属信息的存量会话归请求者。
     *
     * @return 会话 id；不存在或归属不符返回 null（调用方 400/404）
     */
    public String useSession(String userId, String sessionId) {
        return useSession(userId, DEFAULT_ACCOUNT, sessionId);
    }

    public String useSession(String userId, String accountId, String sessionId) {
        safeName(userId);
        String account = accountOf(accountId);
        safeName(account);
        safeName(sessionId);
        loadIfPersisted(sessionId);
        if (!sessionMessages.containsKey(sessionId)) return null;
        String owner = userIdOf(sessionId);
        if (owner != null && !owner.equals(userId)) return null;
        var md = sessionMetadata.get(sessionId);
        if (md == null) {
            // 无账户归属的旧会话只能归默认账户，不能借切会话跨账号认领。
            if (!DEFAULT_ACCOUNT.equals(account)) return null;
            md = new SessionMetadata(userId, DEFAULT_ACCOUNT,
                com.jujin.harness.market.TimeUtils.nowCnDateTime());
            sessionMetadata.put(sessionId, md);
            writeMeta(sessionId);
        } else if (!account.equals(accountOf(md.accountId))) {
            return null; // 账户级隔离：不能把 A 的会话切到 B
        }
        userSessions.put(sessionKey(userId, account), sessionId);
        if (persistDir != null) writeIndex(userId, account, sessionId);
        return sessionId;
    }

    /**
     * 添加消息到会话
     */
    /** @return 因滚动窗口被淘汰的旧消息（null = 未淘汰），供调用方清理 sidecar */
    ChatMessage addMessage(String sessionId, ChatMessage message) {
        return addMessageWithResult(sessionId, message, false).evicted();
    }

    /** 添加消息并返回落盘结果（恢复流程需要先确认消息已持久化，再补 journal 标记）。 */
    public AddResult addMessageWithResult(String sessionId, ChatMessage message) {
        return addMessageWithResult(sessionId, message, true);
    }

    public AddResult addMessageWithResult(String sessionId, ChatMessage message,
                                          boolean rollbackOnFailure) {
        loadIfPersisted(sessionId);
        List<ChatMessage> messages = sessionMessages.get(sessionId);
        if (messages == null) {
            LOG.warn("Session {} not found, creating new list", sessionId);
            messages = java.util.Collections.synchronizedList(new ArrayList<>());
            sessionMessages.put(sessionId, messages);
        }

        messages.add(message);
        int addedIndex = messages.size() - 1;

        // 限制消息数量；返回被淘汰的消息，避免 ChatBlockStore 全文成为孤儿。
        ChatMessage evicted = null;
        if (messages.size() > MAX_MESSAGES_PER_SESSION) {
            evicted = messages.remove(0);
            addedIndex--;
        }

        // 更新最后活跃时间
        SessionMetadata metadata = sessionMetadata.get(sessionId);
        if (metadata != null) {
            metadata.lastActiveAt = com.jujin.harness.market.TimeUtils.nowCnDateTime();
        }

        boolean persisted = persistSession(sessionId, messages);
        ChatMessage resultEvicted = evicted;
        if (!persisted && rollbackOnFailure) {
            // 落盘失败时回滚内存，避免恢复流程重试把同一条消息叠加在内存里。
            synchronized (messages) {
                int idx = addedIndex >= 0 && addedIndex < messages.size()
                    && messages.get(addedIndex) == message ? addedIndex : -1;
                if (idx < 0) {
                    // 从尾部找：同一实例被追加多次时回滚本次最后一次追加。
                    for (int i = messages.size() - 1; i >= 0; i--) {
                        if (messages.get(i) == message) { idx = i; break; }
                    }
                }
                if (idx >= 0) {
                    messages.remove(idx);
                    if (evicted != null) {
                        messages.add(0, evicted);
                        resultEvicted = null;   // 已放回内存，调用方不能再清理它的 sidecar
                    }
                }
            }
        }
        // userId → sessionId 索引落盘（重启续聊）
        var md = sessionMetadata.get(sessionId);
        if (persistDir != null && md != null) {
            writeIndex(md.userId, md.accountId, sessionId);
        }
        return new AddResult(resultEvicted, persisted);
    }

    /** addMessage 的完整结果。 */
    public record AddResult(ChatMessage evicted, boolean persisted) {}

    /** 账户级索引：sessions/{userId}.{account}.session；默认账户同时写旧索引。 */
    private void writeIndex(String userId, String accountId, String sessionId) {
        boolean interrupted = Thread.interrupted();
        try {
            java.nio.file.Files.createDirectories(persistDir);
            String account = accountOf(accountId);
            java.nio.file.Files.writeString(indexPath(userId, account),
                safeName(sessionId), java.nio.charset.StandardCharsets.UTF_8);
            if (DEFAULT_ACCOUNT.equals(account)) {
                java.nio.file.Files.writeString(legacyIndexPath(userId),
                    safeName(sessionId), java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private Path indexPath(String userId, String accountId) {
        return persistDir.resolve(safeName(userId) + "." + safeName(accountOf(accountId))
            + ".session");
    }

    private Path legacyIndexPath(String userId) {
        return persistDir.resolve(safeName(userId) + ".session");
    }

    // ── 落盘（AtomicWrite 原子替换；先内存后文件，单一写入口=本类）──

    /**
     * 会话落盘 — v2 格式：{@code {"schema":"chat.v2","messages":[...]}}。
     *
     * <p>每条消息同时写 {@code content}（纯文本投影，v1 消费方与人可读）与
     * {@code blocks}（结构化块序列，v2 回放用）。v1 文件（裸消息数组）仍可读，
     * 见 {@link #loadIfPersisted}。
     */
    private boolean persistSession(String sessionId, List<ChatMessage> messages) {
        if (persistDir == null) return true;
        // 取消与收尾回答可能同时发生：中断位会让 FileChannel 立即失败，而历史
        // 已经生成；落盘期间暂时清位，写完恢复，避免既丢回答又把中断状态吞掉。
        boolean interrupted = Thread.interrupted();
        try {
            java.nio.file.Files.createDirectories(persistDir);
            var rows = new java.util.ArrayList<Map<String, Object>>();
            // 快照迭代：addMessage 与 truncate/clear 可能并发，synchronizedList 的
            // 迭代器本身不持锁，直接 for-each 会 CME 或写出半截历史。
            java.util.List<ChatMessage> snapshot;
            synchronized (messages) {
                snapshot = java.util.List.copyOf(messages);
            }
            for (ChatMessage m : snapshot) {
                var row = new java.util.LinkedHashMap<String, Object>();
                row.put("role", m.role().name());
                row.put("content", m.content());
                if (m.hasBlocks()) row.put("blocks", serializeBlocks(m.blocks()));
                row.put("timestamp", m.timestamp().toString());
                rows.add(row);
            }
            var root = new java.util.LinkedHashMap<String, Object>();
            root.put("schema", SCHEMA_V2);
            root.put("messages", rows);
            Path file = persistDir.resolve(safeName(sessionId) + ".json");
            // 历史落盘必须 fsync：崩溃/断电后已返回的最终回答不能只停在页缓存
            com.jujin.harness.kernel.AtomicWrite.writeForce(file,
                com.jujin.freeway.commons.json.JsonUtils.toJson(root));
            writeMeta(sessionId);
            return true;
        } catch (Exception e) {
            LOG.warn("会话 {} 落盘失败（不影响对话）: {}", sessionId, e.getMessage());
            return false;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** 块序列 → API/落盘共用的 JSON 行（type 判别字段 + 各块字段）。 */
    public static java.util.List<Map<String, Object>> blocksToJson(List<MessageBlock> blocks) {
        return serializeBlocks(blocks);
    }

    /** 块序列 → JSON 行（type 判别字段 + 各块字段）。 */
    private static java.util.List<Map<String, Object>> serializeBlocks(List<MessageBlock> blocks) {
        var out = new java.util.ArrayList<Map<String, Object>>(blocks.size());
        for (MessageBlock b : blocks) {
            var o = new java.util.LinkedHashMap<String, Object>();
            o.put("type", b.type());
            switch (b) {
                case MessageBlock.Text t -> o.put("text", t.text());
                case MessageBlock.Thinking th -> {
                    o.put("thinking", th.thinking());
                    if (th.signature() != null) o.put("signature", th.signature());
                }
                case MessageBlock.ToolUse u -> {
                    o.put("toolCallId", u.toolCallId());
                    o.put("name", u.name());
                    o.put("argsSummary", u.argsSummary());
                }
                case MessageBlock.ToolResult r -> {
                    o.put("toolCallId", r.toolCallId());
                    o.put("name", r.name());
                    o.put("summary", r.summary());
                    if (r.detailRef() != null) o.put("detailRef", r.detailRef());
                }
                case MessageBlock.Attachment a -> {
                    o.put("name", a.name());
                    o.put("attachmentId", a.attachmentId());
                    o.put("kind", a.kind());
                }
            }
            out.add(o);
        }
        return out;
    }

    /** JSON 行 → 块序列（未知 type 跳过——前向兼容）。 */
    private static java.util.List<MessageBlock> parseBlocks(com.jujin.freeway.commons.json.JsonArray arr) {
        if (arr == null || arr.isEmpty()) return List.of();
        var out = new java.util.ArrayList<MessageBlock>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            var o = arr.getObject(i);
            if (o == null) continue;
            String type = o.getString("type");
            if (type == null) continue;
            switch (type) {
                case "text" -> out.add(new MessageBlock.Text(nvl(o.getString("text"))));
                case "thinking" -> out.add(new MessageBlock.Thinking(
                    nvl(o.getString("thinking")), o.getString("signature")));
                case "tool_use" -> out.add(new MessageBlock.ToolUse(
                    o.getString("toolCallId"), nvl(o.getString("name")),
                    nvl(o.getString("argsSummary"))));
                case "tool_result" -> out.add(new MessageBlock.ToolResult(
                    o.getString("toolCallId"), nvl(o.getString("name")),
                    nvl(o.getString("summary")), o.getString("detailRef")));
                case "attachment" -> out.add(new MessageBlock.Attachment(
                    nvl(o.getString("name")), o.getString("attachmentId"),
                    nvl(o.getString("kind"))));
                default -> LOG.debug("会话块类型未知（跳过）: {}", type);
            }
        }
        return out;
    }

    private static String nvl(String s) { return s != null ? s : ""; }

    /**
     * meta sidecar（sess_xxx.meta.json）— 归属/时间戳的落盘真源。
     * 会话 json 只存消息数组（历史格式，不动）；多会话切换器需要跨重启的
     * 归属关系，sidecar 是最低侵入的载体（索引文件只指向"当前"会话）。
     */
    private boolean writeMeta(String sessionId) {
        if (persistDir == null) return true;
        var md = sessionMetadata.get(sessionId);
        if (md == null) return true;
        try {
            var o = new java.util.LinkedHashMap<String, Object>();
            o.put("userId", md.userId);
            o.put("accountId", md.accountId);
            o.put("createdAt", md.createdAt.toString());
            o.put("lastActiveAt", md.lastActiveAt.toString());
            if (!md.recentAttachments.isEmpty()) {
                o.put("recentAttachments", md.recentAttachments);
                o.put("attachmentsTurn", md.attachmentsTurn);
            }
            o.put("turnCount", md.turnCount);
            if (md.lastReminder != null) o.put("lastReminder", md.lastReminder);
            if (md.memorySnapshot != null) o.put("memorySnapshot", md.memorySnapshot);
            if (md.title != null && !md.title.isBlank()) o.put("title", md.title);
            com.jujin.harness.kernel.AtomicWrite.writeForce(
                persistDir.resolve(safeName(sessionId) + ".meta.json"),
                com.jujin.freeway.commons.json.JsonUtils.toJson(o));
            metaWriteFailed.remove(sessionId);
            return true;
        } catch (Exception e) {
            metaWriteFailed.add(sessionId);
            LOG.warn("会话 {} meta 落盘失败（不影响对话）: {}", sessionId, e.getMessage());
            return false;
        }
    }

    /** D6：最近一次 meta sidecar 写入是否成功（独立于主消息 persisted 的可观测状态）。 */
    public boolean metaPersisted(String sessionId) {
        return !metaWriteFailed.contains(sessionId);
    }

    /** D6：当前 meta 写失败待恢复的会话快照（测试/观测）。 */
    public java.util.Set<String> metaWriteFailedSessions() {
        return java.util.Set.copyOf(metaWriteFailed);
    }

    /** meta sidecar 读回（内存缺失时）；无 sidecar 的存量会话保持 null。 */
    private void loadMetadataIfPersisted(String sessionId) {
        if (persistDir == null || sessionMetadata.containsKey(sessionId)) return;
        Path f = persistDir.resolve(safeName(sessionId) + ".meta.json");
        if (!java.nio.file.Files.exists(f)) return;
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                java.nio.file.Files.readString(f, java.nio.charset.StandardCharsets.UTF_8));
            if (o == null) return;
            var md = new SessionMetadata(
                o.getString("userId"),
                o.getString("accountId") != null ? o.getString("accountId") : DEFAULT_ACCOUNT,
                java.time.LocalDateTime.parse(o.getString("createdAt")));
            String last = o.getString("lastActiveAt");
            if (last != null) md.lastActiveAt = java.time.LocalDateTime.parse(last);
            var atts = o.getArray("recentAttachments");
            if (atts != null && atts.size() > 0) {
                var ids = new java.util.ArrayList<String>();
                for (int i = 0; i < atts.size(); i++) {
                    String id = atts.getString(i);
                    if (id != null) ids.add(id);
                }
                md.recentAttachments = ids;
                Integer at = o.getInt("attachmentsTurn");
                md.attachmentsTurn = at != null ? at : 0;
            }
            Integer tc = o.getInt("turnCount");
            if (tc != null) md.turnCount = tc;
            String rem = o.getString("lastReminder");
            if (rem != null) md.lastReminder = rem;
            String memSnap = o.getString("memorySnapshot");
            if (memSnap != null) md.memorySnapshot = memSnap;
            String title = o.getString("title");
            if (title != null && !title.isBlank()) md.title = title;
            sessionMetadata.put(sessionId, md);
        } catch (Exception e) {
            LOG.warn("会话 {} meta 恢复失败（忽略）: {}", sessionId, e.getMessage());
        }
    }

    /** 重启后恢复：会话文件存在且内存未加载 → 读回。 */
    private void loadIfPersisted(String sessionId) {
        if (persistDir == null) return;
        if (sessionMessages.containsKey(sessionId)) return;
        Path file = persistDir.resolve(safeName(sessionId) + ".json");
        if (!java.nio.file.Files.exists(file)) return;
        try {
            String raw = java.nio.file.Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
            var messages = java.util.Collections.synchronizedList(new ArrayList<ChatMessage>());
            // parseObject 对数组根会抛 IllegalArgumentException —— 先看首字符决定格式
            boolean v2 = raw.stripLeading().startsWith("{");
            var root = v2 ? com.jujin.freeway.commons.json.JsonUtils.parseObject(raw) : null;
            if (root != null && SCHEMA_V2.equals(root.getString("schema"))) {
                // v2：{"schema":"chat.v2","messages":[{role,content,blocks,timestamp}]}
                var arr = root.getArray("messages");
                if (arr != null) for (int i = 0; i < arr.size(); i++) {
                    var o = arr.getObject(i);
                    messages.add(new ChatMessage(
                        ChatMessage.Role.valueOf(o.getString("role")),
                        o.getString("content"),
                        parseBlocks(o.getArray("blocks")),
                        java.time.LocalDateTime.parse(o.getString("timestamp"))));
                }
            } else {
                // v1：裸消息数组（无 blocks）——按单 Text 块规范化
                var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(raw);
                if (arr != null) for (int i = 0; i < arr.size(); i++) {
                    var o = arr.getObject(i);
                    messages.add(new ChatMessage(
                        ChatMessage.Role.valueOf(o.getString("role")),
                        o.getString("content"),
                        java.time.LocalDateTime.parse(o.getString("timestamp"))));
                }
            }
            sessionMessages.put(sessionId, messages);
            LOG.info("会话 {} 从落盘恢复（{} 条消息）", sessionId, messages.size());
        } catch (Exception e) {
            LOG.warn("会话 {} 恢复失败（空会话继续）: {}", sessionId, e.getMessage());
        }
    }

    /**
     * 从 index 起截断（消息编辑重发：index=被编辑的 user 消息位置，其后全部丢弃）。
     * 本地视图与服务端真源必须同断——否则刷新复活被删消息。
     */
    /** @return 被移除的消息（供调用方清理工具结果 sidecar）；无效索引返回空表 */
    public List<ChatMessage> truncateFrom(String sessionId, int index) {
        return truncateFromWithResult(sessionId, index).removed();
    }

    /** 截断并返回落盘结果；失败时回滚内存并保留磁盘旧快照，调用方不得清理 journal/sidecar。 */
    public TruncateResult truncateFromWithResult(String sessionId, int index) {
        loadIfPersisted(sessionId);
        List<ChatMessage> messages = sessionMessages.get(sessionId);
        if (messages == null) return new TruncateResult(List.of(), true);
        List<ChatMessage> removed;
        boolean persisted;
        synchronized (messages) {
            if (index < 0 || index >= messages.size()) {
                return new TruncateResult(List.of(), true);
            }
            removed = List.copyOf(messages.subList(index, messages.size()));
            messages.subList(index, messages.size()).clear();
            persisted = persistSession(sessionId, messages);
            if (!persisted) {
                // 主消息文件未落盘：内存回滚到旧视图，避免“本进程已截断、重启复活旧消息”。
                messages.addAll(index, removed);
            }
            if (persisted) {
                // 分支已改写：旧的附件窗口/记忆快照属于被丢弃的后半段，必须清掉，
                // 否则下一轮会继续注入已删除分支的附件和记忆。落盘失败时不改 meta，
                // 避免重启后旧消息还在而附件/记忆上下文先丢。
                var md = sessionMetadata.get(sessionId);
                if (md != null) {
                    md.recentAttachments = java.util.List.of();
                    md.attachmentsTurn = -1;
                    md.memorySnapshot = null;
                    writeMeta(sessionId);
                }
            }
        }
        LOG.info("Session {} truncated from index {} ({} messages left, persisted={})",
            sessionId, index, messages.size(), persisted);
        return new TruncateResult(removed, persisted);
    }

    /** 截断结果：被移除消息 + 主消息文件是否真正落盘。 */
    public record TruncateResult(List<ChatMessage> removed, boolean persisted) {}

    /**
     * 获取会话消息
     */
    public List<ChatMessage> getMessages(String sessionId) {
        loadIfPersisted(sessionId);
        List<ChatMessage> live = sessionMessages.get(sessionId);
        if (live == null) return List.of();
        // 返回不可变快照：/history 与历史回放可能在 run 追加消息时并发读取。
        synchronized (live) {
            return List.copyOf(live);
        }
    }


    /**
     * 清空会话历史
     */
    // ── 巩固配套（memory-design §3 M2：SessionConsolidator 持久层）──────────

    // ── 附件跨轮窗口（附件跨轮记忆）─────────────────────────

    /** 会话轮次 +1 并返回当前计数（附件窗口的坐标轴）。落盘随消息写搭车
     *  （chat 每轮 bumpTurn 后必有 addMessage → persistSession → writeMeta）。 */
    public int bumpTurn(String sessionId) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        if (md == null) return 0;
        return ++md.turnCount;
    }

    /** 记录本轮随消息携带的附件（空表 = 清位）；窗口从当前轮起算。 */
    public void noteAttachments(String sessionId, java.util.List<String> attachmentIds) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        if (md == null) return;
        md.recentAttachments = attachmentIds == null ? java.util.List.of() : List.copyOf(attachmentIds);
        md.attachmentsTurn = attachmentIds != null && !attachmentIds.isEmpty() ? md.turnCount : -1;
        writeMeta(sessionId);
    }

    /**
     * 会话改名（空/blank = 清除自定义标题回落到 preview）。
     * 须在 writeMeta 前设置（meta sidecar 是 title 的落盘真源）。
     *
     * @return 是否成功（会话不存在/归属不符 false）
     */
    public boolean rename(String userId, String sessionId, String title) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        if (md == null || !userId.equals(md.userId)) return false;
        String t = title != null ? title.strip() : "";
        md.title = t.isEmpty() ? null : (t.length() > 60 ? t.substring(0, 60) : t);
        writeMeta(sessionId);
        return true;
    }

    /** 末次注入的日期快照（null = 本会话从未注入）。 */
    public String currentReminder(String sessionId) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        return md != null ? md.lastReminder : null;
    }

    /** 记录日期快照（与注入同轮落 meta）。 */
    public void noteReminder(String sessionId, String reminder) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        if (md == null) return;
        md.lastReminder = reminder;
        writeMeta(sessionId);
    }

    /**
     * 会话级长期记忆快照（前缀稳定纪律，cindy 三层装配 context 层语义）：
     * 首次注入时快照，此后整个会话复用——system 前缀逐字节稳定。
     * null = 尚未快照；空串 = 已快照且无记忆（两者都跳过注入，但语义不同）。
     */
    public String memorySnapshot(String sessionId) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        return md != null ? md.memorySnapshot : null;
    }

    /** 写入/清空会话记忆快照（与快照决策同轮落 meta）。 */
    public void noteMemorySnapshot(String sessionId, String snapshot) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        if (md == null) return;
        md.memorySnapshot = snapshot == null ? "" : snapshot;
        writeMeta(sessionId);
    }

    /** 会话最近附件 id（无则空表）。 */
    public java.util.List<String> recentAttachments(String sessionId) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        return md != null ? md.recentAttachments : java.util.List.of();
    }

    /** 距附件附着已过几轮（无附着返回 Integer.MAX_VALUE）。 */
    public int attachmentsTurnsSince(String sessionId) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        if (md == null || md.attachmentsTurn < 0) return Integer.MAX_VALUE;
        return md.turnCount - md.attachmentsTurn;
    }

    /** 会话归属账户（未知/旧会话返回 null；调用方按 DEFAULT_ACCOUNT 兜底）。 */
    public String sessionAccount(String sessionId) {
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        return md != null ? accountOf(md.accountId) : null;
    }

    /** 会话归属用户（未知返回 null）。 */
    public String userIdOf(String sessionId) {
        loadMetadataIfPersisted(sessionId);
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
                // meta sidecar 也是 sess_*.json；不能把它当成一个会话 id。
                if (name.startsWith("sess_") && name.endsWith(".json")
                    && !name.endsWith(".meta.json"))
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
        loadMetadataIfPersisted(sessionId);
        var md = sessionMetadata.get(sessionId);
        String userId = md != null ? md.userId : null;
        String account = md != null ? accountOf(md.accountId) : DEFAULT_ACCOUNT;
        sessionMessages.remove(sessionId);
        sessionMetadata.remove(sessionId);

        // 从 userSessions 中移除，并删掉该账户的索引文件
        userSessions.entrySet().removeIf(e -> {
            if (!e.getValue().equals(sessionId)) return false;
            if (persistDir != null && userId != null) {
                deleteQuietly(indexPath(userId, account));
                if (DEFAULT_ACCOUNT.equals(account)) deleteQuietly(legacyIndexPath(userId));
            }
            return true;
        });
        // 删会话文件本身 + 水位线 sidecar（不删 = 重启复活/孤儿堆积）
        memoryWatermarks.remove(sessionId);
        if (persistDir != null) {
            deleteQuietly(persistDir.resolve(safeName(sessionId) + ".json"));
            deleteQuietly(persistDir.resolve(safeName(sessionId) + ".meta.json"));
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
        return currentSessionId(userId, DEFAULT_ACCOUNT);
    }

    public String currentSessionId(String userId, String accountId) {
        String account = accountOf(accountId);
        String key = sessionKey(userId, account);
        String current = userSessions.get(key);
        if (current != null) return current;
        if (persistDir == null) return null;
        Path idx = indexPath(userId, account);
        if (!java.nio.file.Files.exists(idx) && DEFAULT_ACCOUNT.equals(account)) {
            idx = legacyIndexPath(userId);
        }
        try {
            if (!java.nio.file.Files.exists(idx)) return null;
            String sid = java.nio.file.Files.readString(idx).strip();
            if (sid.isEmpty() || !java.nio.file.Files.exists(
                    persistDir.resolve(safeName(sid) + ".json"))) return null;
            loadMetadataIfPersisted(sid);
            var md = sessionMetadata.get(sid);
            String sessionAccount = md != null ? accountOf(md.accountId) : DEFAULT_ACCOUNT;
            if (!account.equals(sessionAccount)) return null;
            userSessions.put(key, sid);
            return sid;
        } catch (Exception e) {
            LOG.warn("读取当前会话索引失败: {}", e.getMessage());
            return null;
        }
    }

    public List<SessionInfo> getUserSessions(String userId) {
        return getUserSessions(userId, DEFAULT_ACCOUNT);
    }

    public List<SessionInfo> getUserSessions(String userId, String accountId) {
        String account = accountOf(accountId);
        var byId = new java.util.LinkedHashMap<String, SessionInfo>();

        // 1) 内存元数据（本次进程内活跃的会话）
        for (var e : sessionMetadata.entrySet()) {
            if (!userId.equals(e.getValue().userId)) continue;
            if (!account.equals(accountOf(e.getValue().accountId))) continue;
            String sid = e.getKey();
            loadIfPersisted(sid);
            List<ChatMessage> msgs = sessionMessages.get(sid);
            byId.put(sid, new SessionInfo(sid, userId, e.getValue().createdAt,
                e.getValue().lastActiveAt, msgs != null ? msgs.size() : 0, previewOf(sid),
                e.getValue().title));
        }

        // 2) 磁盘 meta sidecar（重启后内存空 — 归属真源）
        if (persistDir != null && Files.isDirectory(persistDir)) {
            try (var files = Files.list(persistDir)) {
                for (Path f : files.toList()) {
                    String name = f.getFileName().toString();
                    if (!name.endsWith(".meta.json")) continue;
                    String sid = name.substring(0, name.length() - ".meta.json".length());
                    if (byId.containsKey(sid)) continue;
                    loadMetadataIfPersisted(sid);
                    var md = sessionMetadata.get(sid);
                    if (md == null || !userId.equals(md.userId)) continue;
                    if (!account.equals(accountOf(md.accountId))) continue;
                    loadIfPersisted(sid);
                    List<ChatMessage> msgs = sessionMessages.get(sid);
                    byId.put(sid, new SessionInfo(sid, userId, md.createdAt,
                        md.lastActiveAt, msgs != null ? msgs.size() : 0, previewOf(sid), md.title));
                }
            } catch (Exception e) {
                LOG.warn("列会话（sidecar）失败: {}", e.getMessage());
            }

            // 3) 存量兜底：无 sidecar 的旧会话 — 索引指向的那一个归该用户
            String current = currentSessionId(userId, account);
            if (current != null && !byId.containsKey(current)
                    && Files.exists(persistDir.resolve(safeName(current) + ".json"))) {
                loadIfPersisted(current);
                loadMetadataIfPersisted(current);
                var md = sessionMetadata.get(current);
                List<ChatMessage> msgs = sessionMessages.get(current);
                byId.put(current, new SessionInfo(current, userId,
                    md != null ? md.createdAt : com.jujin.harness.market.TimeUtils.nowCnDateTime(),
                    md != null ? md.lastActiveAt : com.jujin.harness.market.TimeUtils.nowCnDateTime(),
                    msgs != null ? msgs.size() : 0, previewOf(current),
                    md != null ? md.title : null));
            }
        }

        // 最近活跃在前
        var list = new ArrayList<>(byId.values());
        list.sort((a, b) -> b.lastActiveAt().compareTo(a.lastActiveAt()));
        return list;
    }

    /** 会话预览（首条 user 消息 ≤40 字符；无消息会话为 ""）。 */
    private String previewOf(String sessionId) {
        List<ChatMessage> msgs = sessionMessages.get(sessionId);
        if (msgs == null) return "";
        synchronized (msgs) {
            for (ChatMessage m : msgs) {
                if (m.role() == ChatMessage.Role.USER && m.content() != null && !m.content().isBlank()) {
                    String c = m.content().strip().replaceAll("\\s+", " ");
                    return c.length() > 40 ? c.substring(0, 40) + "…" : c;
                }
            }
        }
        return "";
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
        final String accountId;
        final LocalDateTime createdAt;
        LocalDateTime lastActiveAt;
        // ── 附件跨轮窗口（附件跨轮记忆：最近一次随消息带的附件 + 轮次坐标）──
        java.util.List<String> recentAttachments = java.util.List.of();
        int attachmentsTurn = -1;   // 附件附着时的 turn 计数；-1 = 无
        int turnCount = 0;          // 会话级单调轮次（不随滚动窗口漂移，故不用消息下标）
        String lastReminder;        // 末次注入的日期快照（变更才注入——latest_reminder 语义）
        String memorySnapshot;      // 会话级长期记忆快照（前缀稳定纪律：会话内逐字节不漂移；null = 未快照）
        String title;               // 用户自定义标题（null = 用 preview）

        SessionMetadata(String userId, String accountId, LocalDateTime createdAt) {
            this.userId = userId;
            this.accountId = accountOf(accountId);
            this.createdAt = createdAt;
            this.lastActiveAt = createdAt;
        }
    }

    /** 会话信息 */
    public record SessionInfo(
        String sessionId,
        String userId,
        LocalDateTime createdAt,
        LocalDateTime lastActiveAt,
        int messageCount,
        String preview,
        String title
    ) {}

    /** 消息搜索结果（跨会话线性扫描；limit 由调用方限制）。 */
    public record MessageHit(String sessionId, String sessionTitle, String role, int messageIndex,
                             String timestamp, String snippet) {}

    /**
     * 跨会话消息搜索 — 对当前用户的会话消息做大小写不敏感子串匹配。
     *
     * <p>当前实现是线性扫描（会话上限 100 条/会话），不建 FTS；命中内容包含正文与
     * 工具块摘要/附件名。返回按消息时间倒序，最多 {@code limit} 条。</p>
     */
    public List<MessageHit> search(String userId, String accountId, String query, int limit) {
        if (userId == null || query == null || query.isBlank() || limit <= 0) return List.of();
        String needle = query.strip().toLowerCase(java.util.Locale.ROOT);
        if (needle.length() > 100) needle = needle.substring(0, 100);
        int max = Math.min(limit, 50);
        var hits = new java.util.ArrayList<MessageHit>();
        for (SessionInfo s : getUserSessions(userId, accountId)) {
            List<ChatMessage> msgs = getMessages(s.sessionId());
            synchronized (msgs) {
                for (int i = 0; i < msgs.size(); i++) {
                    ChatMessage m = msgs.get(i);
                    String hay = searchable(m);
                    int pos = hay.toLowerCase(java.util.Locale.ROOT).indexOf(needle);
                    if (pos < 0) continue;
                    String title = s.title() != null && !s.title().isBlank() ? s.title() : s.preview();
                    hits.add(new MessageHit(s.sessionId(), title, m.role().name().toLowerCase(),
                        i, m.timestamp() != null ? m.timestamp().toString() : "",
                        snippet(hay, pos, needle.length())));
                }
            }
        }
        hits.sort((a, b) -> b.timestamp().compareTo(a.timestamp()));
        return hits.size() > max ? List.copyOf(hits.subList(0, max)) : List.copyOf(hits);
    }

    private static String searchable(ChatMessage m) {
        var sb = new StringBuilder(m.content() != null ? m.content() : "");
        for (MessageBlock b : m.blocks()) {
            sb.append('\n');
            switch (b) {
                case MessageBlock.Text t -> sb.append(t.text());
                case MessageBlock.ToolUse u -> sb.append(u.name()).append(' ').append(u.argsSummary());
                case MessageBlock.ToolResult r -> sb.append(r.name()).append(' ').append(r.summary());
                case MessageBlock.Attachment a -> sb.append(a.name()).append(' ').append(a.kind());
                case MessageBlock.Thinking th -> { /* 思考过程不参与消息搜索 */ }
            }
        }
        return sb.toString();
    }

    private static String snippet(String hay, int pos, int len) {
        int start = Math.max(0, pos - 60);
        int end = Math.min(hay.length(), pos + len + 120);
        String s = hay.substring(start, end).replaceAll("\\s+", " ").strip();
        return (start > 0 ? "…" : "") + s + (end < hay.length() ? "…" : "");
    }
}
