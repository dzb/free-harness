package com.jujin.harness.diagnosis.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 研究笔记账本 — append-only、按股票过滤、损坏行跳过。 */
class ResearchNoteStoreTest {

    @Test
    void appendAndReadNewestFirst(@TempDir Path dir) throws Exception {
        var store = new ResearchNoteStore(dir.resolve("notes/notes.jsonl"));
        store.append("600519", "提价", "飞天提价落地", List.of("白酒"));
        store.append(null, null, "大盘缩量", List.of());

        var all = store.recent(10, null);
        assertEquals(2, all.size());
        assertEquals("大盘缩量", all.get(0).get("text"), "新的在前");
        assertEquals("飞天提价落地", all.get(1).get("text"));

        var one = store.recent(10, "600519");
        assertEquals(1, one.size());
        assertEquals("600519", one.get(0).get("code"));
        assertTrue(String.valueOf(one.get(0).get("id")).length() > 0);
    }

    @Test
    void corruptLinesAreSkipped(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("notes.jsonl");
        Files.createDirectories(dir);
        var store = new ResearchNoteStore(f);
        store.append("000858", null, "渠道调研", List.of());
        Files.writeString(f, "not-json\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        var rows = store.recent(10, null);
        assertEquals(1, rows.size());
        assertEquals("渠道调研", rows.get(0).get("text"));
    }

    @Test
    void blankTextRejected(@TempDir Path dir) {
        var store = new ResearchNoteStore(dir.resolve("notes.jsonl"));
        assertThrows(IllegalArgumentException.class, () -> store.append(null, null, "  ", List.of()));
    }
}
