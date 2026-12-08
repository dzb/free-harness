package com.jujin.harness.infra.document;

import com.jujin.freeway.db.Database;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 文档片段层：分块检索、owner 隔离、去重刷新、删除。 */
class DocumentChunkStoreTest {

    private static Database db;
    private static DocumentChunkStore store;

    @BeforeAll
    static void setUp(@TempDir Path dir) {
        db = TestDbs.tempSqlite(dir);
        store = new DocumentChunkStore(db);
    }

    @AfterAll
    static void tearDown() { db.close(); }

    @Test
    void attachmentSearchAndOwnerIsolation() {
        String text = "消费税征求意见稿。\n\n白酒消费税征收环节后移，批发出售环节按销售额征收。";
        int chunks = store.indexAttachment("u1", "sess_1", "att_1", "白酒税研究.pdf", text);
        assertTrue(chunks > 0);
        assertTrue(store.hasAttachment("u1", "att_1"));
        assertFalse(store.hasAttachment("u2", "att_1"));

        var mine = store.search("消费税", 8, "u1");
        assertFalse(mine.isEmpty(), "上传者应能检索自己的附件");
        assertEquals("attachment", mine.get(0).source());
        assertEquals("白酒税研究.pdf", mine.get(0).title());
        assertTrue(mine.get(0).snippet().contains("消费税"));

        assertTrue(store.search("消费税", 8, "u2").isEmpty(), "A 用户附件不能给 B 用户");
        assertTrue(store.delete("att-" + shortHash("u1|att_1"), "u2") == false,
            "非 owner 不能删除");
        assertFalse(store.search("消费税", 8, "u1").isEmpty());
    }

    @Test
    void webChunksAreGlobalAndDedupByContent() {
        assertTrue(store.indexWeb("https://example.com/policy", "政策原文",
            "证监会发布减持新规，自 2026 年起实施。\n\n过渡期安排另行通知。") > 0);

        assertFalse(store.search("减持新规", 8, "anyone").isEmpty(), "网页片段全局共享");
        assertEquals(0, store.indexWeb("https://example.com/policy", "政策原文",
            "证监会发布减持新规，自 2026 年起实施。\n\n过渡期安排另行通知。"),
            "同内容不重复切块");

        assertTrue(store.indexWeb("https://example.com/policy", "政策原文-更新",
            "证监会发布减持新规补充说明，过渡期延长至一年。") > 0);
        assertTrue(store.search("补充说明", 8, "").stream()
            .anyMatch(h -> "政策原文-更新".equals(h.title())));
    }

    @Test
    void noteIngestListStatsAndDelete() {
        var r = store.indexNote("u3", "估值笔记", "https://notes.local/1",
            "三档估值：保守/中性/乐观。", null);
        assertNotNull(r.docId());
        assertTrue(r.chunks() > 0);

        var docs = store.documents("u3", 10);
        assertTrue(docs.stream().anyMatch(d -> r.docId().equals(d.docId())
            && "note".equals(d.source())));
        var stats = store.stats("u3");
        assertTrue(stats.documents() >= 1 && stats.chunks() >= 1);

        assertFalse(store.search("三档估值", 8, "u4").stream()
            .anyMatch(h -> r.docId().equals(h.docId())), "笔记按用户隔离");
        assertFalse(store.delete(r.docId(), "u4"));
        assertTrue(store.delete(r.docId(), "u3"));
        assertTrue(store.search("三档估值", 8, "u3").stream()
            .noneMatch(h -> r.docId().equals(h.docId())));
    }

    @Test
    void blankAndOversizedInputsAreSafe() {
        assertEquals(0, store.indexAttachment("u1", "", "", "x", "  "));
        assertEquals(0, store.indexWeb(null, "t", "c"));
        assertTrue(store.search("", 8, "u1").isEmpty());
        assertTrue(store.search("x", 0, "u1").isEmpty());

        String huge = "长文本。".repeat(60_000);
        assertTrue(store.indexNote("u5", "大文档", "", huge, null).chunks() > 0,
            "超大文本按上限截断后仍可入库");
    }

    @Test
    void ftsSyntaxInjectionFallsBack() {
        store.indexWeb("https://example.com/q", "Q", "quote test content");
        assertNotNull(store.search("\"AND\" OR (", 8, ""));
    }

    private static String shortHash(String s) {
        // 与 store 的 docId 规则保持一致的测试辅助（sha256 前 24 位）
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString().substring(0, 24);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
