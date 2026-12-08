package com.jujin.harness.infra.web;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.db.PoolConfig;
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
    void indexAndSearchCjk() {
        idx.index("https://www.csrc.gov.cn/notice1", "消费税征求意见稿",
            "白酒消费税征收环节后移试点方案：批发出售环节按销售额 11.6% 征收……", "deepseek-fetch");
        var hits = idx.search("消费税", 5);
        assertFalse(hits.isEmpty(), "中文子串应命中");
        assertEquals("https://www.csrc.gov.cn/notice1", hits.get(0).get("url"));
        assertTrue(hits.get(0).get("excerpt").toString().contains("消费税"));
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
        var hits = idx.search("beta", 5);
        assertFalse(hits.isEmpty(), "刷新后的新内容可检索");
        assertEquals("标题A-新", hits.get(0).get("title"));
    }

    @Test
    void staleDocumentMarked() {
        // 直接写一条 40 天前的记录（模拟旧抓取）
        idx.index("https://old.example.com/x", "旧政策", "旧内容 old policy text", "t");
        db.execute("UPDATE documents SET fetched_at = ? WHERE url = ?",
            java.time.Instant.now().minus(40, java.time.temporal.ChronoUnit.DAYS).toString(),
            "https://old.example.com/x");

        var hits = idx.search("old policy", 5);
        var marked = hits.stream().filter(h -> h.get("url").equals("https://old.example.com/x"))
            .findFirst().orElseThrow();
        assertTrue(marked.get("excerpt").toString().contains("⏳旧"), "超龄文档应标旧");
        assertTrue(((Number) marked.get("ageDays")).longValue() >= 40);
    }

    @Test
    void blankContentIgnored() {
        idx.index("https://x/empty", "空", "  ", "t");
        assertTrue(idx.search("空", 5).isEmpty());
        idx.index(null, "无url", "内容", "t");
        idx.index("https://x/nullcontent", "有url", null, "t");  // 不抛
    }

    @Test
    void ftsSyntaxInjectionFallsBack() {
        idx.index("https://x/q", "Q", "quote test content", "t");
        var hits = idx.search("\"AND\" OR (", 5);
        assertNotNull(hits);
    }

    @Test
    void tableIsSourceOfTruthNoRebuildSemantics() {
        // 与 DiagnosisSearchIndex 不同：documents 表即真源，无 count 重建语义。
        // FTS 损坏 → 搜索退化为 LIKE-only（真源完好，仍可检索——这正是"表为真源"的含义）；
        // 重 fetch 刷新 → MATCH 也恢复。
        idx.index("https://x/persist", "持久", "持久内容 persistence", "t");
        db.execute("DELETE FROM documents_fts");
        var degraded = idx.search("持久", 5);
        assertFalse(degraded.isEmpty(), "FTS 损坏但真源完好——LIKE 兜底仍可检索");

        idx.index("https://x/persist", "持久", "重新 fetch 的持久内容", "t");
        assertFalse(idx.search("持久", 5).isEmpty(), "重 fetch 刷新后 MATCH 也恢复");
    }

    private int countByUrl(String url) {
        return db.query("SELECT COUNT(*) AS n FROM documents WHERE url = ?", url)
            .one(com.jujin.freeway.db.Row.class).map(r -> r.asInt("n")).orElse(0);
    }
}
