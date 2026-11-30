package com.jujin.harness.app.research;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 研究报告导出 — 落盘、列表、路径穿越拒绝。 */
class ReportStoreTest {

    @Test
    void saveAndListMarkdown(@TempDir Path dir) throws Exception {
        var store = new ReportStore(dir.resolve("reports"));
        Map<String, Object> saved = store.save("600519", "茅台复盘", "## 结论\n\n继续持有。");
        String id = String.valueOf(saved.get("id"));
        assertTrue(id.matches("\\d{8}-\\d{6}-\\d{3}.*"), id);
        assertTrue(String.valueOf(saved.get("url")).equals("/api/reports/" + id));
        Path f = store.resolve(id).orElseThrow();
        String body = Files.readString(f, StandardCharsets.UTF_8);
        assertTrue(body.startsWith("# 茅台复盘"), body);
        assertTrue(body.contains("继续持有"));

        var list = store.list(10);
        assertEquals(1, list.size());
        assertEquals("茅台复盘", list.get(0).title());
        assertEquals(id, list.get(0).id());
    }

    @Test
    void illegalIdsResolveToEmpty(@TempDir Path dir) throws Exception {
        var store = new ReportStore(dir.resolve("reports"));
        store.save(null, "x", "y");
        assertTrue(store.resolve("../../etc/passwd").isEmpty());
        assertTrue(store.resolve("20261130-120000-000").isEmpty());
        assertTrue(store.resolve(null).isEmpty());
        Files.writeString(dir.resolve("reports/notes.md"), "x");
        assertTrue(store.resolve("notes").isEmpty(), "非时间戳 id 不暴露任意文件");
    }

    @Test
    void emptyMarkdownRejected(@TempDir Path dir) {
        var store = new ReportStore(dir.resolve("reports"));
        assertThrows(IllegalArgumentException.class, () -> store.save(null, "t", "  "));
    }
}
