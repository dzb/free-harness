package com.jujin.harness.app.chat.program;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** inbox 存储：排序/合并/已读/上限/TTL/隔离/损坏/落盘失败/非法 id/内存。 */
class ProgramInboxStoreTest {

    @TempDir
    Path dir;

    private ProgramInboxStore store() { return new ProgramInboxStore(dir); }

    private static ProgramNotice n(String sid, String task, ProgramNotice.Status status,
                                   String title, long createdAt) {
        return new ProgramNotice("pn-" + task, sid, ProgramSource.LOOP, task, status,
            title, "摘要", createdAt, 0L);
    }

    @Test
    void listsNewestFirst() {
        var s = store();
        long now = System.currentTimeMillis();
        s.record("s1", n("s1", "a", ProgramNotice.Status.SUCCESS, "A", now - 2000));
        s.record("s1", n("s1", "b", ProgramNotice.Status.FAILED, "B", now - 1000));
        s.record("s1", n("s1", "c", ProgramNotice.Status.SUCCESS, "C", now));

        var list = s.list("s1", false);
        assertEquals(List.of("C", "B", "A"), list.stream().map(ProgramNotice::title).toList());
        assertEquals(3, s.unread("s1"));
        assertEquals(3, s.list("s1", true).size());
    }

    @Test
    void mergesSameSourceAndTaskKeepingIdentity() {
        var s = store();
        long now = System.currentTimeMillis();
        var first = s.record("s1", n("s1", "a", ProgramNotice.Status.WAITING, "等待", now))
            .notice();
        assertTrue(s.markRead("s1", first.id()));

        var second = s.record("s1", new ProgramNotice("ignored", "s1", ProgramSource.LOOP,
            "a", ProgramNotice.Status.WAITING, "等待", "摘要", now + 1000, 0L)).notice();

        assertEquals(first.id(), second.id(), "合并保留首次 id");
        assertEquals(first.createdAt(), second.createdAt(), "合并保留首次 createdAt");
        assertFalse(second.unread(), "内容完全相同保留已读");
        assertEquals(1, s.list("s1", false).size());

        var changed = s.record("s1", new ProgramNotice("ignored2", "s1", ProgramSource.LOOP,
            "a", ProgramNotice.Status.SUCCESS, "完成", "摘要", now + 2000, 99L)).notice();
        assertEquals(first.id(), changed.id());
        assertTrue(changed.unread(), "内容/状态变化重置未读");
        assertEquals(first.createdAt(), changed.createdAt());
    }

    @Test
    void markReadAllReadAndClear() {
        var s = store();
        long now = System.currentTimeMillis();
        var a = s.record("s1", n("s1", "a", ProgramNotice.Status.SUCCESS, "A", now)).notice();
        s.record("s1", n("s1", "b", ProgramNotice.Status.SUCCESS, "B", now + 1));

        assertTrue(s.markRead("s1", a.id()));
        assertFalse(s.markRead("s1", a.id()), "重复标记返回 false");
        assertFalse(s.markRead("s1", "missing"));
        assertEquals(1, s.unread("s1"));
        assertEquals(1, s.markAllRead("s1"));
        assertEquals(0, s.markAllRead("s1"));
        assertEquals(0, s.unread("s1"));

        assertTrue(s.clear("s1"));
        assertFalse(s.clear("s1"));
        assertTrue(s.list("s1", false).isEmpty());
    }

    @Test
    void capsAtFiftyAndPrunesTtl() {
        var s = store();
        long now = System.currentTimeMillis();
        for (int i = 0; i < 60; i++) {
            assertTrue(s.record("s1", n("s1", "t" + i, ProgramNotice.Status.SUCCESS,
                "T" + i, now - 10_000 + i)).ok());
        }
        var list = s.list("s1", false);
        assertEquals(ProgramInboxStore.MAX_PER_SESSION, list.size());
        assertEquals("T59", list.get(0).title());

        long old = now - ProgramInboxStore.TTL_MS - 60_000;
        var expired = new ProgramNotice("pn-old", "s1", ProgramSource.LOOP, "old",
            ProgramNotice.Status.SUCCESS, "OLD", "x", old, 0L);
        s.record("s1", expired);
        assertFalse(s.list("s1", false).stream().anyMatch(x -> x.title().equals("OLD")),
            "超过 7 天的通知必须被清理");
    }

    @Test
    void sessionsAreIsolatedAndPersist() {
        var s = store();
        long now = System.currentTimeMillis();
        s.record("s1", n("s1", "a", ProgramNotice.Status.SUCCESS, "A", now));
        s.record("s2", n("s2", "b", ProgramNotice.Status.SUCCESS, "B", now));

        assertEquals(1, s.list("s1", false).size());
        assertEquals("B", s.list("s2", false).get(0).title());
        assertTrue(Files.exists(dir.resolve("s1.json")));

        var reloaded = store();
        assertEquals("A", reloaded.list("s1", false).get(0).title());
    }

    @Test
    void corruptedFileFallsBackToEmptyAndBadEntriesDropped() throws Exception {
        Files.writeString(dir.resolve("s1.json"), "{broken", StandardCharsets.UTF_8);
        assertTrue(store().list("s1", false).isEmpty());

        Files.writeString(dir.resolve("s2.json"),
            "{\"notices\":[{\"id\":\"x\",\"sessionId\":\"s2\",\"source\":\"magic\","
                + "\"status\":\"success\"},{\"id\":\"ok\",\"sessionId\":\"s2\","
                + "\"source\":\"loop\",\"status\":\"success\",\"title\":\"好\","
                + "\"createdAt\":" + System.currentTimeMillis() + "}]}",
            StandardCharsets.UTF_8);
        var list = store().list("s2", false);
        assertEquals(1, list.size());
        assertEquals("好", list.get(0).title());
    }

    @Test
    void saveFailureRollsBack() throws Exception {
        Path asFile = dir.resolve("not-a-dir");
        Files.writeString(asFile, "x", StandardCharsets.UTF_8);
        var s = new ProgramInboxStore(asFile);

        var out = s.record("s1", n("s1", "a", ProgramNotice.Status.SUCCESS, "A",
            System.currentTimeMillis()));

        assertFalse(out.ok());
        assertTrue(out.error().contains("落盘失败"), out.error());
        assertTrue(s.list("s1", false).isEmpty(), "失败不得更新缓存");
    }

    @Test
    void invalidSessionIdAndMismatchRejected() {
        var s = store();
        var bad = n("s1", "a", ProgramNotice.Status.SUCCESS, "A", System.currentTimeMillis());
        assertFalse(s.record("../escape", bad).ok());
        assertFalse(s.record("s1", new ProgramNotice("pn", "s2", ProgramSource.LOOP, "a",
            ProgramNotice.Status.SUCCESS, "A", "x", 1L, 0L)).ok());
        assertFalse(s.record("s1", null).ok());
    }

    @Test
    void memoryModeWorksWithoutPersistence() {
        var s = new ProgramInboxStore();
        long now = System.currentTimeMillis();
        assertTrue(s.record("s1", n("s1", "a", ProgramNotice.Status.SUCCESS, "A", now)).ok());
        assertEquals(1, s.list("s1", false).size());
        assertNotNull(s.list("s1", false).get(0));
    }

    @Test
    void closedSessionDropsLateEmitsUntilReopened() {
        var s = store();
        long now = System.currentTimeMillis();
        s.record("s1", n("s1", "a", ProgramNotice.Status.SUCCESS, "A", now));
        s.closeSession("s1");
        s.emit(n("s1", "late", ProgramNotice.Status.SUCCESS, "迟到", now + 1));
        assertTrue(s.list("s1", true).stream().noneMatch(x -> x.title().equals("迟到")),
            "closed 会话的迟到通知必须丢弃");

        s.openSession("s1");
        s.emit(n("s1", "again", ProgramNotice.Status.SUCCESS, "恢复", now + 2));
        assertTrue(s.list("s1", true).stream().anyMatch(x -> x.title().equals("恢复")));
    }

    @Test
    void clearStillDeletesFileAfterClose() throws Exception {
        var s = store();
        s.record("s1", n("s1", "a", ProgramNotice.Status.SUCCESS, "A",
            System.currentTimeMillis()));
        assertTrue(Files.exists(dir.resolve("s1.json")));
        s.closeSession("s1");
        assertTrue(s.clear("s1"));
        assertFalse(Files.exists(dir.resolve("s1.json")));
    }
}
