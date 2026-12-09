package com.jujin.harness.app.chat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具结果全文 sidecar — block delta 模型中 {@code ToolResult.detailRef} 的落地。
 *
 * <p>对标 chat-demo 的 signature 机制：它把网页全文加密进 signature，服务端解密
 * 后拼回该轮提问末尾，从而实现"追问网页细节不必重新抓取"。我们没有加密凭证，
 * 用本地 sidecar 达到同样效果——**回放摘要（省 token），追问按需注入全文**。
 *
 * <p>目录：{@code sessions/blocks/{sessionId}/{detailRef}}（detailRef 由
 * {@link #save} 生成，UUID 无横线 + .txt）。会话清理时整目录删除。
 *
 * <p>体积上限：单条 256KB（超出截断——工具结果本就该在 ToolRuntime 侧降级，
 * 这里只是兜底）。
 */
public final class ChatBlockStore {

    private static final Logger LOG = LoggerFactory.getLogger(ChatBlockStore.class);

    /** 单条全文上限（字符）；超过截断。 */
    static final int MAX_DETAIL_CHARS = 256 * 1024;

    private final Path root;

    /** @param sessionsDir 会话落盘目录（DataLayout.sessionsDir()；null = 不落盘） */
    public ChatBlockStore(Path sessionsDir) {
        this.root = sessionsDir != null ? sessionsDir.resolve("blocks") : null;
    }

    /**
     * 存工具结果全文。
     *
     * @return detailRef（相对文件名，如 {@code 3f2a...txt}）；null = 未启用或内容过短无需存
     */
    public synchronized String save(String sessionId, String toolName, String detail) {
        if (root == null || detail == null || detail.isBlank()) return null;
        // 短结果不存——摘要已足够
        if (detail.length() <= 2_000) return null;
        try {
            Path dir = root.resolve(ChatSessionStore.safeName(sessionId));
            Files.createDirectories(dir);
            String ref = UUID.randomUUID().toString().replace("-", "") + ".txt";
            String text = detail.length() > MAX_DETAIL_CHARS
                ? detail.substring(0, MAX_DETAIL_CHARS) + "\n…（超长截断）"
                : detail;
            com.jujin.harness.kernel.AtomicWrite.write(dir.resolve(ref), text);
            LOG.debug("Block detail saved: {} {} ({} chars)", sessionId, ref, detail.length());
            return ref;
        } catch (Exception e) {
            LOG.warn("Block detail save failed for {}: {}", sessionId, e.getMessage());
            return null;
        }
    }

    /** 读回全文；缺失/越权/未启用返回 null。 */
    public String load(String sessionId, String detailRef) {
        if (root == null || detailRef == null || detailRef.isBlank()) return null;
        // detailRef 由本类生成（uuid.txt）——白名单校验防路径逃逸
        if (!detailRef.matches("[a-f0-9]{32}\\.txt")) return null;
        try {
            Path f = root.resolve(ChatSessionStore.safeName(sessionId)).resolve(detailRef);
            return Files.isRegularFile(f)
                ? Files.readString(f, StandardCharsets.UTF_8) : null;
        } catch (Exception e) {
            LOG.debug("Block detail load failed for {}: {}", sessionId, e.getMessage());
            return null;
        }
    }

    /** 删除单条工具结果 sidecar（消息截断/编辑重发时调用）。 */
    public void delete(String sessionId, String detailRef) {
        if (root == null || detailRef == null || !detailRef.matches("[a-f0-9]{32}\\.txt")) return;
        try {
            Files.deleteIfExists(root.resolve(ChatSessionStore.safeName(sessionId)).resolve(detailRef));
        } catch (Exception e) {
            LOG.debug("Block detail delete failed for {}: {}", sessionId, e.getMessage());
        }
    }

    /**
     * 对账一个会话的工具结果 sidecar：删除当前消息不再引用的旧文件。
     * 只处理本会话目录；调用方需确保该会话没有活跃 run。
     *
     * @return 删除的孤儿文件数
     */
    public synchronized int reconcile(String sessionId, List<ChatMessage> messages) {
        if (root == null || sessionId == null || messages == null || messages.isEmpty()) {
            // 空表可能来自加载失败而非“真的没有消息”：不拿它当权威删光目录。
            return 0;
        }
        var refs = new java.util.HashSet<String>();
        if (messages != null) {
            for (var message : messages) {
                if (message == null) continue;
                for (var block : message.blocks()) {
                    if (block instanceof MessageBlock.ToolResult result
                        && result.detailRef() != null
                        && result.detailRef().matches("[a-f0-9]{32}\\.txt")) {
                        refs.add(result.detailRef());
                    }
                }
            }
        }
        int removed = 0;
        try {
            Path dir = root.resolve(ChatSessionStore.safeName(sessionId));
            if (!Files.isDirectory(dir)) return 0;
            try (var files = Files.list(dir)) {
                for (Path f : files.toList()) {
                    String name = f.getFileName().toString();
                    // .txt.tmp 是 AtomicWrite 崩溃残留；非 .txt 文件不动。
                    boolean orphanTxt = name.endsWith(".txt") && !refs.contains(name);
                    boolean temp = name.endsWith(".txt.tmp");
                    if (!orphanTxt && !temp) continue;
                    try {
                        if (Files.deleteIfExists(f)) removed++;
                    } catch (IOException ignored) { }
                }
            }
            try { Files.deleteIfExists(dir); } catch (IOException ignored) { }
        } catch (Exception e) {
            LOG.debug("Block sidecar reconcile failed for {}: {}", sessionId, e.getMessage());
        }
        return removed;
    }

    /** 删除一个会话的全部 sidecar（会话清空/删除时调用）。 */
    public void deleteSession(String sessionId) {
        if (root == null) return;
        try {
            Path dir = root.resolve(ChatSessionStore.safeName(sessionId));
            if (!Files.isDirectory(dir)) return;
            try (var files = Files.list(dir)) {
                for (Path f : files.toList()) {
                    try { Files.deleteIfExists(f); } catch (IOException ignored) { }
                }
            }
            Files.deleteIfExists(dir);
        } catch (Exception e) {
            LOG.debug("Block sidecar cleanup failed for {}: {}", sessionId, e.getMessage());
        }
    }
}
