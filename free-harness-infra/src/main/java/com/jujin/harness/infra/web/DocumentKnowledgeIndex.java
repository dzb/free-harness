package com.jujin.harness.infra.web;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.infra.document.DocumentChunkStore;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * web 沉淀知识层 — agent 用 web_fetch 抓到的页面全文落库，一次性 fetch 变成可检索资产
 * （数据层再规划阶段 C：web 结果不再纯透传）。
 *
 * <p>本表是**网页全文归档**：内容只来自 fetch 写入，去重按 url hash（重复 fetch =
 * 刷新内容与时间）。**唯一检索面**是 {@link DocumentChunkStore} 的片段层
 * （{@code knowledge_chunks_fts}）；本类不再维护第二套 documents_fts。
 *
 * <p>**时效性**：金融信息保质期短——每条带 fetched_at；片段检索结果按更新时间标旧。
 *
 * <p>落库 fail-soft：写失败不影响 fetch 本身（调用方已拿到内容）。
 */
public final class DocumentKnowledgeIndex {

    private static final Logger LOG = LoggerFactory.getLogger(DocumentKnowledgeIndex.class);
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
        // 旧版维护的 documents_fts 已无读取方（检索统一走 DocumentChunkStore）；删除残留索引。
        db.execute("DROP TABLE IF EXISTS documents_fts");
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
                });
            }
            LOG.debug("Document indexed: {} ({} chars)",
                com.jujin.harness.kernel.SecretRedactor.urlForLog(url), trimmed.length());
            // 片段级 RAG 是唯一检索面（失败不影响全文归档）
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

}
