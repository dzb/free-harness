package com.jujin.harness.infra.document;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 文档 RAG 知识层 — 分块、落库、FTS 检索、来源引用。
 *
 * <p>与 {@link com.jujin.harness.infra.web.DocumentKnowledgeIndex} 的关系：
 * 后者保留「按 URL 的网页全文真源」，本类把全文拆成可检索片段，并额外接收
 * chat 附件与 API 文本。网页全文仍走原表；本类负责片段级 RAG。
 *
 * <p>检索是**词法 FTS**（FTS5 + CJK LIKE 兜底），不依赖 embedding：
 * 这与仓库既有记忆设计的取舍一致（见 docs/memory-design.md）。向量检索留后续，
 * 本类元数据/片段结构不阻塞替换。
 *
 * <p>隔离：网页片段 owner=""（全局共享）；附件/API 片段 owner=userId。
 * 检索命中 = 全局 + 当前用户，绝不把 A 用户附件给 B 用户。
 */
public final class DocumentChunkStore {

    private static final Logger LOG = LoggerFactory.getLogger(DocumentChunkStore.class);

    public static final int MAX_CONTENT_CHARS = 200_000;
    public static final int MAX_TITLE_CHARS = 500;
    public static final int MAX_CHUNKS_PER_DOC = 200;
    public static final int SNIPPET_CHARS = 420;

    private final Database db;
    private final TextChunker chunker = new TextChunker(
        TextChunker.DEFAULT_CHUNK_CHARS, TextChunker.DEFAULT_OVERLAP_CHARS, MAX_CHUNKS_PER_DOC);
    private final Object writeLock = new Object();

    /** 文档列表项（不含全文）。 */
    public record Document(String docId, String source, String title, String url, String owner,
                           String sessionId, int chunks, String updatedAt) {}

    /** 检索命中片段。 */
    public record Hit(String chunkId, String docId, String source, String title, String url,
                      String owner, String sessionId, int chunkIndex, int chunks,
                      String content, String snippet, long ageDays) {}

    public record Stats(int documents, int chunks) {}

    /** 文本入库结果；chunks=0 表示内容为空/未变化/写入失败。 */
    public record IndexResult(String docId, int chunks) {}

    @Inject
    public DocumentChunkStore(Database db) {
        this.db = db;
        ensureTable();
    }

    private void ensureTable() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS knowledge_documents (
              doc_id       TEXT PRIMARY KEY,
              source       TEXT NOT NULL,
              title        TEXT,
              url          TEXT,
              owner        TEXT NOT NULL,
              session_id   TEXT,
              content_hash TEXT NOT NULL,
              chunk_count  INTEGER NOT NULL,
              updated_at   TEXT NOT NULL
            )""");
        db.execute("""
            CREATE TABLE IF NOT EXISTS knowledge_chunks (
              chunk_id    TEXT PRIMARY KEY,
              doc_id      TEXT NOT NULL,
              chunk_index INTEGER NOT NULL,
              title       TEXT,
              content     TEXT NOT NULL
            )""");
        db.execute("CREATE INDEX IF NOT EXISTS idx_kchunks_doc ON knowledge_chunks(doc_id)");
        db.execute("CREATE VIRTUAL TABLE IF NOT EXISTS knowledge_chunks_fts USING fts5("
            + "chunk_id UNINDEXED, title, content, tokenize='unicode61')");
    }

    /** 网页全文 → 片段（owner 为空，全局共享）。返回片段数，0 表示跳过。 */
    public int indexWeb(String url, String title, String content) {
        if (url == null || url.isBlank() || content == null || content.isBlank()) return 0;
        return index("web-" + shortHash(url), "web", title, url, "", "", content);
    }

    /**
     * chat 附件 → 片段（owner/user 隔离）。
     *
     * @return 片段数；内容为空/未变化时 0
     */
    public int indexAttachment(String userId, String sessionId, String attachmentId,
                               String name, String content) {
        if (userId == null || userId.isBlank() || attachmentId == null
            || attachmentId.isBlank() || content == null || content.isBlank()) return 0;
        String docId = "att-" + shortHash(userId + "|" + attachmentId);
        return index(docId, "attachment", name, "", userId, sessionId, content);
    }

    /** 附件是否已入索引（attachmentId 不可变，用于避免每轮重复抽取全文）。 */
    public boolean hasAttachment(String userId, String attachmentId) {
        if (userId == null || userId.isBlank() || attachmentId == null
            || attachmentId.isBlank()) return false;
        // 表已在构造器建好；这里不再跑 ensureTable——请求路径的 DDL 会在数据采集
        // 持事务时撞上 freeway 的跨线程事务守卫，导致整条对话直接失败（2026-12-09）。
        try {
            return db.query("SELECT 1 FROM knowledge_documents WHERE doc_id = ?",
                "att-" + shortHash(userId + "|" + attachmentId))
                .one(Row.class).isPresent();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * API/手工文本 → 片段。
     *
     * @param docId null 时生成 note-{uuid}；更新已有文档时传原 docId
     * @param owner 非空；全局网页不允许从该入口写
     */
    public IndexResult indexNote(String owner, String title, String url, String content,
                                 String docId) {
        if (owner == null || owner.isBlank() || content == null || content.isBlank()) {
            return new IndexResult(null, 0);
        }
        String id = docId == null || docId.isBlank()
            ? "note-" + shortHash(owner + "|" + System.nanoTime()) : docId.strip();
        if (!id.matches("[A-Za-z0-9._-]{1,80}")) return new IndexResult(null, 0);
        return new IndexResult(id, index(id, "note", title, url, owner, "", content));
    }

    private int index(String docId, String source, String title, String url, String owner,
                      String sessionId, String content) {
        String clean = content.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (clean.isEmpty()) return 0;
        if (clean.length() > MAX_CONTENT_CHARS) clean = clean.substring(0, MAX_CONTENT_CHARS);
        String hash = sha256(clean);
        String safeTitle = clip(title, MAX_TITLE_CHARS);
        String safeUrl = clip(url, 2000);
        String safeOwner = owner == null ? "" : owner.strip();
        String safeSession = clip(sessionId, 64);

        synchronized (writeLock) {
            try {
                var existing = db.query("SELECT content_hash, chunk_count, owner "
                    + "FROM knowledge_documents WHERE doc_id = ?", docId)
                    .one(Row.class).orElse(null);
                if (existing != null && !safeOwner.equals(existing.asString("owner"))) {
                    return 0;   // 不允许跨 owner 覆盖同名 docId
                }
                if (existing != null && hash.equals(existing.asString("content_hash"))) {
                    return 0;   // 同内容不重复切块/写 FTS
                }
                var chunks = chunker.chunk(clean);
                if (chunks.isEmpty()) return 0;
                String now = Instant.now().toString();
                db.transaction(() -> {
                    // 旧片段先摘 FTS 再删表（FTS5 无级联）
                    for (Row r : db.query("SELECT chunk_id FROM knowledge_chunks WHERE doc_id = ?", docId)
                            .list(Row.class)) {
                        db.execute("DELETE FROM knowledge_chunks_fts WHERE chunk_id = ?",
                            r.asString("chunk_id"));
                    }
                    db.execute("DELETE FROM knowledge_chunks WHERE doc_id = ?", docId);
                    db.execute("""
                        INSERT OR REPLACE INTO knowledge_documents
                          (doc_id, source, title, url, owner, session_id, content_hash,
                           chunk_count, updated_at)
                        VALUES(?,?,?,?,?,?,?,?,?)""",
                        docId, source, safeTitle, safeUrl, safeOwner, safeSession,
                        hash, chunks.size(), now);
                    for (int i = 0; i < chunks.size(); i++) {
                        String chunkId = docId + "#" + i;
                        String c = chunks.get(i);
                        db.execute("INSERT INTO knowledge_chunks"
                                + "(chunk_id, doc_id, chunk_index, title, content) VALUES(?,?,?,?,?)",
                            chunkId, docId, i, safeTitle, c);
                        db.execute("INSERT INTO knowledge_chunks_fts(chunk_id, title, content) "
                            + "VALUES(?,?,?)", chunkId, safeTitle, c);
                    }
                });
                LOG.debug("Document chunks indexed: {} ({}, {} chunks)", docId, source, chunks.size());
                return chunks.size();
            } catch (Exception e) {
                LOG.warn("文档分块落库失败 {}（不影响调用方）: {}", docId, e.getMessage());
                return 0;
            }
        }
    }

    /**
     * 片段检索：FTS 优先，CJK 子串 LIKE 兜底；命中范围 = 全局网页 + owner。
     *
     * @param owner null/空 = 只检索全局网页
     */
    public List<Hit> search(String query, int limit, String owner) {
        if (query == null || query.isBlank() || limit <= 0) return List.of();
        int max = Math.min(limit, 30);
        String q = query.strip();
        String safeOwner = owner == null ? "" : owner.strip();
        var merged = new LinkedHashMap<String, Hit>();

        try {
            String phrase = escapePhrase(q);
            String sql = """
                SELECT k.chunk_id, k.doc_id, k.chunk_index, k.title, k.content,
                       d.source, d.url, d.owner, d.session_id, d.chunk_count, d.updated_at
                FROM knowledge_chunks_fts f
                JOIN knowledge_chunks k ON k.chunk_id = f.chunk_id
                JOIN knowledge_documents d ON d.doc_id = k.doc_id
                WHERE knowledge_chunks_fts MATCH ?
                  AND (d.owner = '' OR d.owner = ?)
                ORDER BY bm25(knowledge_chunks_fts, 0.0, 2.0, 1.0)
                LIMIT ?""";
            for (Row r : db.query(sql, phrase, safeOwner, max * 2).list(Row.class)) {
                addHit(merged, r, q);
            }
        } catch (Exception e) {
            LOG.debug("knowledge FTS 失败（转 LIKE）: {}", e.getMessage());
        }

        try {
            String like = "%" + likeEscape(q) + "%";
            String sql = """
                SELECT k.chunk_id, k.doc_id, k.chunk_index, k.title, k.content,
                       d.source, d.url, d.owner, d.session_id, d.chunk_count, d.updated_at
                FROM knowledge_chunks k
                JOIN knowledge_documents d ON d.doc_id = k.doc_id
                WHERE (k.content LIKE ? ESCAPE '\\' OR k.title LIKE ? ESCAPE '\\')
                  AND (d.owner = '' OR d.owner = ?)
                ORDER BY d.updated_at DESC
                LIMIT ?""";
            for (Row r : db.query(sql, like, like, safeOwner, max * 2).list(Row.class)) {
                addHit(merged, r, q);
            }
        } catch (Exception e) {
            LOG.warn("knowledge LIKE 兜底失败: {}", e.getMessage());
        }

        return merged.values().stream().limit(max).toList();
    }

    private void addHit(Map<String, Hit> out, Row r, String query) {
        String chunkId = r.asString("chunk_id");
        if (chunkId == null || out.containsKey(chunkId)) return;
        String content = r.asString("content");
        String updatedAt = r.asString("updated_at");
        long ageDays = -1;
        try {
            ageDays = Duration.between(Instant.parse(updatedAt), Instant.now()).toDays();
        } catch (Exception ignored) { }
        out.put(chunkId, new Hit(
            chunkId,
            r.asString("doc_id"),
            r.asString("source"),
            r.asString("title"),
            r.asString("url"),
            r.asString("owner"),
            r.asString("session_id"),
            r.asInt("chunk_index"),
            r.asInt("chunk_count"),
            content,
            snippet(content, query),
            ageDays));
    }

    /** 文档列表：全局网页 + 当前用户（按更新时间倒序）。 */
    public List<Document> documents(String owner, int limit) {
        int max = Math.max(1, Math.min(limit, 100));
        String safeOwner = owner == null ? "" : owner.strip();
        try {
            return db.query("""
                    SELECT doc_id, source, title, url, owner, session_id, chunk_count, updated_at
                    FROM knowledge_documents
                    WHERE owner = '' OR owner = ?
                    ORDER BY updated_at DESC
                    LIMIT ?""", safeOwner, max)
                .list(Row.class).stream().map(r -> new Document(
                    r.asString("doc_id"), r.asString("source"), r.asString("title"),
                    r.asString("url"), r.asString("owner"), r.asString("session_id"),
                    r.asInt("chunk_count"), r.asString("updated_at"))).toList();
        } catch (Exception e) {
            LOG.warn("知识库列表失败: {}", e.getMessage());
            return List.of();
        }
    }

    public Stats stats(String owner) {
        String safeOwner = owner == null ? "" : owner.strip();
        try {
            int docs = db.query("SELECT COUNT(*) AS n FROM knowledge_documents "
                + "WHERE owner = '' OR owner = ?", safeOwner).one(Row.class)
                .map(r -> r.asInt("n")).orElse(0);
            int chunks = db.query("SELECT COUNT(*) AS n FROM knowledge_chunks k "
                + "JOIN knowledge_documents d ON d.doc_id = k.doc_id "
                + "WHERE d.owner = '' OR d.owner = ?", safeOwner).one(Row.class)
                .map(r -> r.asInt("n")).orElse(0);
            return new Stats(docs, chunks);
        } catch (Exception e) {
            return new Stats(0, 0);
        }
    }

    /**
     * 删除文档片段；owner 非空时只能删自己的文档。返回是否删除。
     */
    public boolean delete(String docId, String owner) {
        if (docId == null || docId.isBlank()) return false;
        synchronized (writeLock) {
            try {
                var row = db.query("SELECT owner FROM knowledge_documents WHERE doc_id = ?", docId)
                    .one(Row.class).orElse(null);
                if (row == null) return false;
                String docOwner = row.asString("owner");
                String safeOwner = owner == null ? "" : owner.strip();
                if (!safeOwner.equals(docOwner)) return false;
                db.transaction(() -> {
                    for (Row r : db.query("SELECT chunk_id FROM knowledge_chunks WHERE doc_id = ?", docId)
                            .list(Row.class)) {
                        db.execute("DELETE FROM knowledge_chunks_fts WHERE chunk_id = ?",
                            r.asString("chunk_id"));
                    }
                    db.execute("DELETE FROM knowledge_chunks WHERE doc_id = ?", docId);
                    db.execute("DELETE FROM knowledge_documents WHERE doc_id = ?", docId);
                });
                return true;
            } catch (Exception e) {
                LOG.warn("知识库文档删除失败 {}: {}", docId, e.getMessage());
                return false;
            }
        }
    }

    /** 查询 query 在文本中的首个上下文窗口。 */
    static String snippet(String content, String query) {
        if (content == null) return "";
        if (query == null || query.isBlank()) return clip(content, SNIPPET_CHARS);
        int pos = -1;
        for (String token : query.strip().split("\\s+")) {
            if (token.isBlank()) continue;
            int i = content.indexOf(token);
            if (i >= 0 && (pos < 0 || i < pos)) pos = i;
        }
        if (pos < 0) return clip(content, SNIPPET_CHARS);
        int start = Math.max(0, pos - 80);
        int end = Math.min(content.length(), start + SNIPPET_CHARS);
        String s = content.substring(start, end).strip();
        return (start > 0 ? "…" : "") + s + (end < content.length() ? "…" : "");
    }

    static String escapePhrase(String q) {
        return java.util.Arrays.stream(q.strip().split("\\s+"))
            .map(t -> "\"" + t.replace("\"", "\"\"") + "\"")
            .reduce((a, b) -> a + " " + b).orElse("\"\"");
    }

    static String likeEscape(String q) {
        return q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String v = s.strip();
        return v.length() > max ? v.substring(0, max) : v;
    }

    private static String shortHash(String s) {
        return sha256(s).substring(0, 24);
    }

    private static String sha256(String s) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(s.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
