package com.jujin.harness.app.chat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** abandon journal 登记：按会话隔离、落盘成功后删除、删除失败保留重试。 */
class AbandonedJournalSealTest {

    @TempDir
    Path dir;

    @Test
    void sealDeletesOnlyTheSessionsJournal() throws Exception {
        Path a = dir.resolve("a.jsonl");
        Path b = dir.resolve("b.jsonl");
        Files.writeString(a, "{}\n");
        Files.writeString(b, "{}\n");
        var seal = new AbandonedJournalSeal();
        seal.register("s1", "r1", a);
        seal.register("s2", "r2", b);
        assertTrue(seal.skipped("s1", "r1"));
        assertFalse(seal.skipped("s1", "r2"), "不同会话不能互相跳过");

        seal.seal("s1");
        assertFalse(Files.exists(a));
        assertFalse(seal.skipped("s1", "r1"));
        assertTrue(Files.exists(b), "不能误删其他会话的 journal");
        assertTrue(seal.skipped("s2", "r2"));

        seal.seal("s2");
        assertFalse(Files.exists(b));
    }

    @Test
    void failedDeleteKeepsRegistrationForRetry() throws Exception {
        Path nonEmptyDir = dir.resolve("dir");
        Files.createDirectories(nonEmptyDir);
        Files.writeString(nonEmptyDir.resolve("child"), "x");
        var seal = new AbandonedJournalSeal();
        seal.register("s1", "r1", nonEmptyDir);

        seal.seal("s1");   // 删除非空目录失败，登记必须保留
        assertTrue(seal.skipped("s1", "r1"));
        assertTrue(Files.isDirectory(nonEmptyDir));

        seal.drop("s1");
        assertFalse(seal.skipped("s1", "r1"), "clearSession 后不再跳过");
    }

    @Test
    void dropDoesNotDeleteJournal() throws Exception {
        Path file = dir.resolve("keep.jsonl");
        Files.writeString(file, "{}\n");
        var seal = new AbandonedJournalSeal();
        seal.register("s1", "r1", file);
        seal.drop("s1");
        assertFalse(seal.skipped("s1", "r1"));
        assertTrue(Files.exists(file), "drop 只丢登记，文件由 ChatRunJournal.clear 处理");
    }
}
