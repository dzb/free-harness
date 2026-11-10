package com.jujin.harness.market.memory;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.DataLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 记忆存储 — cindy 模式：markdown shard 文件为真源 + SQLite FTS5 派生索引。
 *
 * <p>记忆本体是**共享的**（不挂 account_id）——市场认知不因账户隔离。
 * 边界：本类是 agent 的**长期沉淀记忆**（五类型/ TTL）；对话原始流在
 * ChatSessionStore（app/chat），诊股 per-ticker 复盘在
 * analyst/memory/DiagnosisMemory——三套系统各管一类"记忆"。
 * shard 文件人可读可编辑；FTS 索引可重建（count 校验）；索引失败不阻塞写路径。
 *
 * <p>写路径：诊断收尾自动写（feedback/stock/digest）+ chat agent 经 memory_write 工具写。
 * 读路径：策展索引注入（user/feedback）+ FTS 按需搜索 + 按 ticker 匹配。
 * TTL：过期记录搜索/列表排除；物理清理由定期任务。
 */
public final class MemoryStore {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryStore.class);
    private static final int MAX_CONTENT = 8_192;   // 单条硬限（cindy hardShardBytes）

    private final Database db;
    private final Path memoryDir;

    @Inject
    public MemoryStore(Database db) {
        this.db = db;
        // 2026-11-07 布局：agent 记忆属 app 级共享（原硬编码 dataRoot/shared/memory 与
        // DataLayout.memoryDir() 分裂——旧目录由 AgentApp.migrateLayout 搬运）
        this.memoryDir = DataLayout.memoryDir();
        ensureTable();
    }

    private void ensureTable() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS memories (
              key        TEXT PRIMARY KEY,
              type       TEXT NOT NULL,
              title      TEXT NOT NULL,
              content    TEXT NOT NULL,
              importance INTEGER NOT NULL DEFAULT 5,
              style_tag  TEXT,
              created_at TEXT NOT NULL,
              updated_at TEXT NOT NULL,
              expires_at TEXT
            )""");
        db.execute("CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts5("
            + "key UNINDEXED, title, content, tokenize='unicode61')");
    }

    // ── 记录 ────────────────────────────────────────────────

    public record MemoryRecord(
        String key, String type, String title, String content,
        int importance, String styleTag,
        Instant createdAt, Instant updatedAt, Instant expiresAt) {}

    /** 写入（key 重复 = 刷新内容/importance/TTL）。fail-soft：文件写失败不抛。 */
    public void write(String type, String key, String title, String content,
                      int importance, String styleTag) {
        if (!MemoryTypes.isValid(type)) throw new IllegalArgumentException("未知类型: " + type);
        if (key == null || key.isBlank()) throw new IllegalArgumentException("key 必填");
        String trimmed = content != null && content.length() > MAX_CONTENT
            ? content.substring(0, MAX_CONTENT) + "…（截断）" : content;
        String now = Instant.now().toString();
        Instant expires = MemoryTypes.expiresAt(type, Instant.now());
        String hash = sha256Short(key);

        try {
            // 1. shard 文件（真源）
            Path shard = memoryDir.resolve(type + "_" + hash + ".md");
            Files.createDirectories(memoryDir);
            String frontmatter = "---\ntitle: " + esc(title) + "\ntype: " + type
                + "\nimportance: " + importance + "\nkey: " + key
                + (styleTag != null && !styleTag.isBlank() ? "\nstyleTag: " + styleTag : "")
                + "\nupdatedAt: " + now + "\n---\n";
            Files.writeString(shard, frontmatter + (trimmed != null ? trimmed : ""),
                StandardCharsets.UTF_8);

            // 2. SQLite 行（检索用）
            db.execute("""
                INSERT OR REPLACE INTO memories
                  (key, type, title, content, importance, style_tag,
                   created_at, updated_at, expires_at)
                VALUES(?,?,?,?,?,?,COALESCE((SELECT created_at FROM memories WHERE key=?),?),
                        ?,?)""",
                key, type, title != null ? title : "", trimmed != null ? trimmed : "",
                importance, styleTag != null && !styleTag.isBlank() ? styleTag : null,
                key, now, now, expires != null ? expires.toString() : null);

            // 3. FTS 同步（先删后插，FTS5 无 ON CONFLICT）
            db.execute("DELETE FROM memory_fts WHERE key = ?", key);
            db.execute("INSERT INTO memory_fts(key, title, content) VALUES(?,?,?)",
                key, title != null ? title : "", trimmed != null ? trimmed : "");
        } catch (Exception e) {
            LOG.warn("记忆写入失败 {}: {}", key, e.getMessage());
        }
    }

    /** 按 key 读取。 */
    public MemoryRecord read(String key) {
        var rows = db.query("SELECT * FROM memories WHERE key = ?", key).list(Row.class);
        return rows.isEmpty() ? null : map(rows.get(0));
    }

    /** 按类型列出（TTL 未过期的，新→旧）。 */
    public List<MemoryRecord> list(String type, int limit) {
        String now = Instant.now().toString();
        return db.query("SELECT * FROM memories WHERE type = ? "
                + "AND (expires_at IS NULL OR expires_at > ?) "
                + "ORDER BY updated_at DESC LIMIT ?", type, now, limit)
            .list(Row.class).stream().map(MemoryStore::map).toList();
    }

    /** 按 ticker 匹配 stock 类型记忆（key 含 ticker 或 content 含 ticker）。 */
    public List<MemoryRecord> byTicker(String code, int limit) {
        String now = Instant.now().toString();
        String pattern = "%" + code + "%";
        return db.query("SELECT * FROM memories WHERE type IN ('stock','feedback') "
                + "AND (key LIKE ? OR content LIKE ?) "
                + "AND (expires_at IS NULL OR expires_at > ?) "
                + "ORDER BY updated_at DESC LIMIT ?", pattern, pattern, now, limit)
            .list(Row.class).stream().map(MemoryStore::map).toList();
    }

    /** 策展索引注入 — 全部 user + feedback + type='stock' 的 top N（TTL 未过期）。 */
    public List<MemoryRecord> curatedIndex(int maxPerType) {
        var out = new ArrayList<MemoryRecord>();
        String now = Instant.now().toString();
        for (String type : MemoryTypes.CURATED) {
            out.addAll(db.query("SELECT * FROM memories WHERE type = ? "
                    + "AND (expires_at IS NULL OR expires_at > ?) "
                    + "ORDER BY importance DESC, updated_at DESC LIMIT ?",
                type, now, maxPerType).list(Row.class).stream().map(MemoryStore::map).toList());
        }
        return out;
    }

    /** 全文搜索 — FTS MATCH + LIKE 兜底，TTL 过滤。 */
    public List<MemoryRecord> search(String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) return List.of();
        ensureTable();
        String now = Instant.now().toString();
        var merged = new LinkedHashMap<String, MemoryRecord>();

        try {
            String phrase = escapePhrase(query.strip());
            for (Row r : db.query("SELECT m.* FROM memory_fts f JOIN memories m ON m.key = f.key "
                    + "WHERE memory_fts MATCH ? AND (m.expires_at IS NULL OR m.expires_at > ?) "
                    + "LIMIT ?", phrase, now, limit).list(Row.class)) {
                var rec = map(r);
                merged.putIfAbsent(rec.key(), rec);
            }
        } catch (Exception ignored) { }
        try {
            String like = "%" + likeEscape(query.strip()) + "%";
            for (Row r : db.query("SELECT * FROM memories WHERE "
                    + "(title LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\') "
                    + "AND (expires_at IS NULL OR expires_at > ?) LIMIT ?",
                like, like, now, limit).list(Row.class)) {
                var rec = map(r);
                merged.putIfAbsent(rec.key(), rec);
            }
        } catch (Exception ignored) { }

        return List.copyOf(merged.values()).stream().limit(limit).toList();
    }

    /** 删除记忆（物理删 shard + 行 + FTS）。 */
    public void delete(String key) {
        String hash = sha256Short(key);
        try { Files.deleteIfExists(memoryDir.resolve("*_" + hash + ".md")); } catch (Exception ignored) { }
        db.execute("DELETE FROM memories WHERE key = ?", key);
        db.execute("DELETE FROM memory_fts WHERE key = ?", key);
    }

    /** 清理过期记忆（定期任务调用）。 */
    public int purgeExpired() {
        String now = Instant.now().toString();
        return db.execute("DELETE FROM memories WHERE expires_at IS NOT NULL AND expires_at <= ?",
            now).rows();
    }

    // ── helpers ─────────────────────────────────────────────

    private static MemoryRecord map(Row r) {
        String exp = r.string("expires_at");
        return new MemoryRecord(
            r.string("key"), r.string("type"), r.string("title"), r.string("content"),
            r.integer("importance") != null ? r.integer("importance") : 5,
            r.string("style_tag"),
            parseOr(r.string("created_at")), parseOr(r.string("updated_at")),
            exp != null ? Instant.parse(exp) : null);
    }

    private static Instant parseOr(String s) {
        try { return s != null ? Instant.parse(s) : null; } catch (Exception e) { return null; }
    }

    private static String esc(String s) { return s != null ? s.replace("\n", " ") : ""; }

    private static String sha256Short(String input) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(input.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString().substring(0, 16);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static String escapePhrase(String q) {
        return java.util.Arrays.stream(q.strip().split("\\s+"))
            .map(t -> "\"" + t.replace("\"", "\"\"") + "\"")
            .reduce((a, b) -> a + " " + b).orElse("\"\"");
    }

    static String likeEscape(String q) {
        return q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
