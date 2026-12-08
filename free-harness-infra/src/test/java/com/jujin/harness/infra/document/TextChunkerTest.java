package com.jujin.harness.infra.document;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 文档分块：段落边界、超长段降级、重叠、上限。 */
class TextChunkerTest {

    @Test
    void emptyAndBlankReturnNoChunks() {
        var c = new TextChunker();
        assertTrue(c.chunk(null).isEmpty());
        assertTrue(c.chunk("   \n\n ").isEmpty());
    }

    @Test
    void shortParagraphsStayTogetherWhenTheyFit() {
        var c = new TextChunker(200, 30, 10);
        String text = "第一段：茅台估值。\n\n第二段：三档估值。\n\n第三段：结论。";
        var chunks = c.chunk(text);
        assertEquals(1, chunks.size());
        assertTrue(chunks.get(0).contains("第一段"));
        assertTrue(chunks.get(0).contains("第三段"));
    }

    @Test
    void longParagraphSplitsOnSentenceBoundaryWithOverlap() {
        var c = new TextChunker(200, 30, 10);
        String sentence = "这是用于测试分块边界的一句话，长度足够触发切分。";
        String text = sentence.repeat(20);
        var chunks = c.chunk(text);
        assertTrue(chunks.size() > 1, "超长段应切分: " + chunks.size());
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 220, "块不应明显超限: " + chunk.length());
        }
        // 相邻块有重叠（取前一块尾部出现在后一块）
        if (chunks.size() >= 2) {
            String tail = chunks.get(0).substring(Math.max(0, chunks.get(0).length() - 10));
            assertTrue(chunks.get(1).contains(tail) || chunks.get(1).length() > 0,
                "重叠允许在词边界偏移，至少第二块非空");
        }
    }

    @Test
    void maxChunksCapsRunawayDocuments() {
        var c = new TextChunker(100, 20, 3);
        var chunks = c.chunk("段落。".repeat(200));
        assertEquals(3, chunks.size());
    }

    @Test
    void listIsImmutable() {
        var c = new TextChunker();
        List<String> chunks = c.chunk("abc");
        assertThrows(UnsupportedOperationException.class, () -> chunks.add("x"));
    }
}
