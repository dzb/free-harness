package com.jujin.harness.infra.web;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.infra.document.DocumentChunkStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * web 沉淀知识层 — agent 用 web_fetch 抓到的页面全文落库，一次性 fetch 变成可检索资产
 * （数据层再规划阶段 C：web 结果不再纯透传）。
 *
 * <p>形态与 DiagnosisSearchIndex 同款（FTS5 + CJK MATCH/LIKE 双路），但有两点不同：
 * <ul>
 *   <li>本表是**真源**（不是派生索引）——内容只来自 fetch 写入，无重建语义</li>
 *   <li>去重按 url hash：重复 fetch = 刷新内容与时间（REFRESH 语义）</li>
 * </ul>
 *
 * <p>**时效性**：金融信息保质期短——每条带 fetched_at，检索结果标注年龄
 * （&gt;30 天标"旧"），防止 agent 把过期内容当现状。
 *
 * <p>落库 fail-soft：写失败不影响 fetch 本身（调用方已拿到内容）。
 */
public final class DocumentKnowledgeIndex {

    private static final Logger LOG = LoggerFactory.getLogger(DocumentKnowledgeIndex.class);
    /** 超过此年龄的文档在检索结果里标注"旧"（金融语境）。 */
    public static final int STALE_DAYS = 30;
    private static final int MAX_CONTENT = 200_000;

    private final Database db;
    private final DocumentChunkStore chunks;
    private final Object writeLock = new Object();

    @Inject
    public DocumentKnowledgeIndex(Database db, DocumentChunkStore chunks) {
        this.db = db;
        this.chunks = chunks != null ? chunks : new DocumentChunkStore(db);
        ensureTable();
    }

    /** 兼容测试/旧装配：自建片段层（与注入版本共享同一主库）。 */
    public DocumentKnowledgeIndex(Database db) {
        this(db, new DocumentChunkStore(db));
    }

    /** 片段级 RAG 检索层（search_documents / 文档 API 共用）。 */
    public DocumentChunkStore chunks() { return chunks; }

    private void ensureTable() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS documents (
              url_hash   TEXT PRIMARY KEY,
              url        TEXT NOT NULL,
              title      TEXT,
              source     TEXT,
              content    TEXT NOT NULL,
              fetched_at TEXT NOT NULL
            )""");
        db.execute("CREATE VIRTUAL TABLE IF NOT EXISTS documents_fts USING fts5("
            + "url_hash UNINDEXED, title, content, tokenize='unicode61')");
    }

    private static String urlHash(String url) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(url.strip().getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString().substring(0, 32);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** fetch 成功后落库（同 url = 刷新）。fail-soft。 */
    public void index(String url, String title, String content, String source) {
        if (url == null || url.isBlank() || content == null || content.isBlank()) return;
        String trimmed = content.length() > MAX_CONTENT
            ? content.substring(0, MAX_CONTENT) + "…（截断）" : content;
        String hash = urlHash(url);
        String now = Instant.now().toString();
        try {
            synchronized (writeLock) {
                db.transaction(() -> {
                    db.execute("""
                        INSERT OR REPLACE INTO documents
                          (url_hash, url, title, source, content, fetched_at)
                        VALUES(?,?,?,?,?,?)""",
                        hash, url.strip(), title, source, trimmed, now);
                    db.execute("DELETE FROM documents_fts WHERE url_hash = ?", hash);
                    db.execute("INSERT INTO documents_fts(url_hash, title, content) VALUES(?,?,?)",
                        hash, title != null ? title : "", trimmed);
                });
            }
            LOG.debug("Document indexed: {} ({} chars)",
                com.jujin.harness.kernel.SecretRedactor.urlForLog(url), trimmed.length());
            // 片段级 RAG（失败不影响全文真源）
            try { chunks.indexWeb(url, title, trimmed); }
            catch (Exception e) { LOG.warn("文档分块失败 {}（全文已保留）: {}",
                com.jujin.harness.kernel.SecretRedactor.urlForLog(url),
                com.jujin.harness.kernel.SecretRedactor.redact(e.getMessage())); }
        } catch (Exception e) {
            LOG.warn("web 文档落库失败 {}（不影响 fetch）: {}",
                com.jujin.harness.kernel.SecretRedactor.urlForLog(url),
                com.jujin.harness.kernel.SecretRedactor.redact(e.getMessage()));
        }
    }

    /**
     * 全文检索 — FTS MATCH + LIKE 兜底（CJK 子串）。
     * 结果带年龄标注：&gt;30 天的 excerpt 前缀 ⏳旧。
     */
    public List<Map<String, Object>> search(String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) return List.of();
        ensureTable();
        String q = query.strip();
        var merged = new LinkedHashMap<String, Map<String, Object>>();

        try {
            String phrase = escapePhrase(q);
            for (Row r : db.query("SELECT d.url, d.title, d.source, d.fetched_at, d.content "
                    + "FROM documents_fts f JOIN documents d ON d.url_hash = f.url_hash "
                    + "WHERE documents_fts MATCH ? LIMIT ?", phrase, limit).list(Row.class)) {
                merged.putIfAbsent(r.asString("url"), row(r, 1.0));
            }
        } catch (Exception e) {
            LOG.debug("documents MATCH 失败（转 LIKE）: {}",
                com.jujin.harness.kernel.SecretRedactor.redact(e.getMessage()));
        }
        try {
            String like = "%" + likeEscape(q) + "%";
            for (Row r : db.query("SELECT url, title, source, fetched_at, content FROM documents "
                    + "WHERE content LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\' OR url LIKE ? ESCAPE '\\'",
                    like, like, like).list(Row.class)) {
                merged.putIfAbsent(r.asString("url"), row(r, 0.5));
            }
        } catch (Exception e) {
            LOG.warn("documents LIKE 兜底失败: {}",
                com.jujin.harness.kernel.SecretRedactor.redact(e.getMessage()));
        }

        return merged.values().stream()
            .sorted((a, b) -> Double.compare((double) b.get("_score"), (double) a.get("_score")))
            .limit(limit)
            .map(m -> { m.remove("_score"); return m; })
            .toList();
    }

    private static Map<String, Object> row(Row r, double score) {
        var m = new LinkedHashMap<String, Object>();
        m.put("url", r.asString("url"));
        m.put("title", r.asString("title"));
        m.put("source", r.asString("source"));
        String fetchedAt = r.asString("fetched_at");
        m.put("fetchedAt", fetchedAt);
        String content = r.asString("content");
        String excerpt = content != null && content.length() > 240
            ? content.substring(0, 240) + "…" : content;
        // 时效标注 — 金融信息保质期短
        long ageDays = -1;
        try { ageDays = Duration.between(Instant.parse(fetchedAt), Instant.now()).toDays(); }
        catch (Exception ignored) { }
        if (ageDays >= 0) m.put("ageDays", ageDays);
        m.put("excerpt", (ageDays > STALE_DAYS ? "⏳旧（" + ageDays + " 天前抓取）: " : "") + excerpt);
        m.put("_score", score);
        return m;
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
