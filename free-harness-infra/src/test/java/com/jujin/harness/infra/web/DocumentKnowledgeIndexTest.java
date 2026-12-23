package com.jujin.harness.infra.web;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.harness.testkit.TestDbs;

/** web 沉淀知识层 — url 去重刷新、CJK 检索、时效标注、fail-soft。 */
class DocumentKnowledgeIndexTest {

    private static Database db;
    private static DocumentKnowledgeIndex idx;

    @BeforeAll
    static void setUp(@TempDir Path dir) {
        db = TestDbs.tempSqlite(dir);
        idx = new DocumentKnowledgeIndex(db);
    }

    @AfterAll
    static void tearDown() { db.close(); }

    @Test
    void indexedWebContentIsSearchableThroughChunkStore() {
        idx.index("https://www.csrc.gov.cn/notice1", "消费税征求意见稿",
            "白酒消费税征收环节后移试点方案：批发出售环节按销售额 11.6% 征收……", "deepseek-fetch");
        var hits = idx.chunks().search("消费税", 5, "");
        assertFalse(hits.isEmpty(), "网页全文应经片段层检索");
        assertEquals("https://www.csrc.gov.cn/notice1", hits.get(0).url());
        assertEquals("消费税征求意见稿", hits.get(0).title());
    }

    @Test
    void webIndexAlsoFeedsChunkRag() {
        idx.index("https://example.com/chunked", "分块政策",
            "第一段。\n\n第二段：减持新规的过渡期安排。", "t");
        var hits = idx.chunks().search("过渡期", 5, "");
        assertFalse(hits.isEmpty(), "网页全文落库同时应可片段检索");
        assertEquals("分块政策", hits.get(0).title());
        assertEquals("https://example.com/chunked", hits.get(0).url());
    }

    @Test
    void sameUrlRefreshesNotDuplicates() {
        idx.index("https://example.com/a", "标题A", "第一版内容 alpha", "t");
        idx.index("https://example.com/a", "标题A-新", "第二版内容 beta gamma", "t");

        assertEquals(1, countByUrl("https://example.com/a"), "同 url 刷新不重复");
        assertEquals("标题A-新", db.query("SELECT title FROM documents WHERE url = ?",
            "https://example.com/a").one(com.jujin.freeway.db.Row.class)
            .map(r -> r.asString("title")).orElse(null));
        assertFalse(idx.chunks().search("beta", 5, "").isEmpty(), "刷新后的新内容可检索");
    }

    @Test
    void blankContentIgnored() {
        idx.index("https://x/empty", "空", "  ", "t");
        assertEquals(0, countByUrl("https://x/empty"));
        idx.index(null, "无url", "内容", "t");
        idx.index("https://x/nullcontent", "有url", null, "t");  // 不抛
    }

    @Test
    void legacyDocumentsFtsIsNotMaintainedOrQueried() {
        idx.index("https://x/lean", "Lean", "旧索引不再存在", "t");
        Integer tables = db.query("SELECT COUNT(*) AS n FROM sqlite_master "
            + "WHERE type = 'table' AND name = 'documents_fts'")
            .one(com.jujin.freeway.db.Row.class).map(r -> r.asInt("n")).orElse(-1);
        assertEquals(0, tables, "old documents_fts must be dropped; single FTS = knowledge_chunks_fts");
        assertFalse(idx.chunks().search("旧索引", 5, "").isEmpty());
    }

    private int countByUrl(String url) {
        return db.query("SELECT COUNT(*) AS n FROM documents WHERE url = ?", url)
            .one(com.jujin.freeway.db.Row.class).map(r -> r.asInt("n")).orElse(0);
    }
}
