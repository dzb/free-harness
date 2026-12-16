package com.jujin.harness.app.chat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;


/** ChatSessionStore 落盘 — 重启恢复会话、原子写无 .tmp 残留、不落盘模式零副作用。 */
class ChatSessionStoreTest {

    @AfterEach
    void clearSandbox() {
        System.clearProperty("harness.data.dir");
    }

    /** ChatSessionStore 直读 DataLayout.sessionsDir() —— 必须沙箱 dataRoot。 */
    private static Path sandbox(Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        return dir.resolve("sessions");
    }

    @Test
    void sessionSurvivesRestart(@TempDir Path dir) throws Exception {
        Path persistDir = sandbox(dir);
        var m1 = new ChatSessionStore(true);
        String sessionId = m1.getOrCreateSession("userA");
        m1.addMessage(sessionId, new ChatMessage(ChatMessage.Role.USER, "你好", LocalDateTime.now()));
        m1.addMessage(sessionId, new ChatMessage(ChatMessage.Role.ASSISTANT, "你好，我是选股助手", LocalDateTime.now()));

        // 模拟重启：全新实例（内存空）
        var m2 = new ChatSessionStore(true);
        var restored = m2.getMessages(sessionId);
        assertEquals(2, restored.size(), "重启后应从落盘恢复");
        assertEquals("你好", restored.get(0).content());
        assertEquals(ChatMessage.Role.ASSISTANT, restored.get(1).role());
        // 文件在，无 .tmp 残留（原子写）
        assertTrue(Files.exists(persistDir.resolve(sessionId + ".json")));
        try (var s = Files.list(persistDir)) {
            assertTrue(s.noneMatch(p -> p.toString().endsWith(".tmp")), "原子写不留临时文件");
        }
    }

    @Test
    void completedAnswerPersistsDespiteInterruptBit(@TempDir Path dir) {
        sandbox(dir);
        var m1 = new ChatSessionStore(true);
        String sessionId = m1.getOrCreateSession("interruptUser");
        m1.addMessage(sessionId, new ChatMessage(
            ChatMessage.Role.USER, "查一下", LocalDateTime.now()));
        Thread.currentThread().interrupt();
        try {
            m1.addMessage(sessionId, new ChatMessage(
                ChatMessage.Role.ASSISTANT, "已完成但停止按钮刚被按下", LocalDateTime.now()));
            assertTrue(Thread.currentThread().isInterrupted(),
                "落盘只临时清中断位，写完后必须恢复，不能吞掉停止信号");
        } finally {
            Thread.interrupted();
        }

        var m2 = new ChatSessionStore(true);
        var restored = m2.getMessages(sessionId);
        assertEquals(2, restored.size(), "中断位不得让已完成回答的落盘丢失");
        assertEquals("已完成但停止按钮刚被按下", restored.get(1).content());
    }

    @Test
    void truncateReportsPersistFailure(@TempDir Path dir) throws Exception {
        Path sessions = sandbox(dir);
        var m = new ChatSessionStore(true);
        String sid = m.getOrCreateSession("truncateUser");
        m.bumpTurn(sid);
        m.noteAttachments(sid, List.of("att-old"));
        m.noteMemorySnapshot(sid, "旧分支记忆");
        m.addMessage(sid, ChatMessage.user("一"));
        m.addMessage(sid, ChatMessage.assistant("二"));
        m.addMessage(sid, ChatMessage.user("三"));
        var blocker = sessions.resolve(sid + ".json.tmp");
        java.nio.file.Files.createDirectories(blocker);   // 原子写的 tmp 路径被目录占用
        try {
            var result = m.truncateFromWithResult(sid, 1);
            assertEquals(2, result.removed().size());
            assertFalse(result.persisted(), "写失败时必须返回落盘失败");
            assertEquals(List.of("一", "二", "三"),
                m.getMessages(sid).stream().map(ChatMessage::content).toList(),
                "落盘失败必须回滚内存，避免本进程截断而重启复活");
            assertEquals(List.of("att-old"), m.recentAttachments(sid),
                "落盘失败时不能先清掉旧附件窗口");
            assertEquals("旧分支记忆", m.memorySnapshot(sid),
                "落盘失败时不能先清掉旧记忆快照");
        } finally {
            java.nio.file.Files.deleteIfExists(blocker);
        }
    }

    @Test
    void addMessageRollbackRemovesOnlyTheFailedAppend(@TempDir Path dir) throws Exception {
        Path sessions = sandbox(dir);
        var m = new ChatSessionStore(true);
        String sid = m.getOrCreateSession("rollbackUser");
        m.addMessage(sid, ChatMessage.user("old"));
        Path blocker = sessions.resolve(sid + ".json.tmp");
        java.nio.file.Files.createDirectories(blocker);
        try {
            var result = m.addMessageWithResult(sid, ChatMessage.user("failed"));
            assertFalse(result.persisted());
            assertEquals(1, m.getMessages(sid).size());
            assertEquals("old", m.getMessages(sid).get(0).content());
        } finally {
            java.nio.file.Files.deleteIfExists(blocker);
        }
    }

    @Test
    void addMessageRollbackRestoresEvictedAndReturnsNoEviction(@TempDir Path dir) throws Exception {
        Path sessions = sandbox(dir);
        var m = new ChatSessionStore(true);
        String sid = m.getOrCreateSession("rollbackFull");
        for (int i = 0; i < 100; i++) {
            m.addMessage(sid, ChatMessage.user("m" + i));
        }
        Path blocker = sessions.resolve(sid + ".json.tmp");
        java.nio.file.Files.createDirectories(blocker);
        try {
            var result = m.addMessageWithResult(sid, ChatMessage.user("overflow"));
            assertFalse(result.persisted());
            assertNull(result.evicted(), "被淘汰消息已回插内存，不能再交给调用方清理 sidecar");
            assertEquals(100, m.getMessages(sid).size());
            assertEquals("m0", m.getMessages(sid).get(0).content());
        } finally {
            java.nio.file.Files.deleteIfExists(blocker);
        }
    }

    @Test
    void addMessageRollbackRemovesTheExactIdentity(@TempDir Path dir) throws Exception {
        Path sessions = sandbox(dir);
        var m = new ChatSessionStore(true);
        String sid = m.getOrCreateSession("rollbackIdentity");
        var timestamp = LocalDateTime.of(2026, 12, 10, 12, 0);
        var first = new ChatMessage(ChatMessage.Role.USER, "same", timestamp);
        var second = new ChatMessage(ChatMessage.Role.USER, "same", timestamp);
        var failed = new ChatMessage(ChatMessage.Role.USER, "same", timestamp);
        m.addMessage(sid, first);
        m.addMessage(sid, second);
        Path blocker = sessions.resolve(sid + ".json.tmp");
        java.nio.file.Files.createDirectories(blocker);
        try {
            var result = m.addMessageWithResult(sid, failed);
            assertFalse(result.persisted());
            assertEquals(2, m.getMessages(sid).size());
            assertSame(first, m.getMessages(sid).get(0), "不能按 equals 删掉更早的同内容消息");
            assertSame(second, m.getMessages(sid).get(1));
        } finally {
            java.nio.file.Files.deleteIfExists(blocker);
        }
    }

    @Test
    void accountsHaveIndependentCurrentSessions(@TempDir Path dir) {
        sandbox(dir);
        var m = new ChatSessionStore(true);
        String a = m.getOrCreateSession("userAcc", "A");
        String b = m.getOrCreateSession("userAcc", "B");
        assertNotEquals(a, b, "账号 A/B 不能共用当前会话");
        assertEquals(a, m.currentSessionId("userAcc", "A"));
        assertEquals(b, m.currentSessionId("userAcc", "B"));
        assertNull(m.useSession("userAcc", "A", b), "不能把 B 的会话切到 A");
        assertEquals(a, m.useSession("userAcc", "A", a));
        m.addMessage(a, new ChatMessage(ChatMessage.Role.USER, "A 的持仓", LocalDateTime.now()));
        assertEquals(1, m.getUserSessions("userAcc", "A").size());
        var bSessions = m.getUserSessions("userAcc", "B");
        assertEquals(1, bSessions.size());
        assertNotEquals(a, bSessions.get(0).sessionId(), "B 不应看到 A 的会话");

        // 重启后账户索引仍指向各自会话
        var m2 = new ChatSessionStore(true);
        assertEquals(a, m2.currentSessionId("userAcc", "A"), "history 在未建会话时也能从索引恢复");
        assertEquals(a, m2.getOrCreateSession("userAcc", "A"));
        assertEquals(b, m2.getOrCreateSession("userAcc", "B"));
        assertEquals("A", m2.sessionAccount(a));
    }

    @Test
    void noPersistModeIsMemoryOnly(@TempDir Path dir) {
        sandbox(dir);
        var m = new ChatSessionStore(false);
        String sessionId = m.getOrCreateSession("userB");
        m.addMessage(sessionId, new ChatMessage(ChatMessage.Role.USER, "测试", LocalDateTime.now()));
        assertFalse(Files.exists(dir.resolve("sessions")), "不落盘模式零副作用");
        assertEquals(1, m.getMessages(sessionId).size());
    }

    @Test
    void attachmentWindowSurvivesRestart(@TempDir Path dir) throws Exception {
        sandbox(dir);
        var m = new ChatSessionStore(true);
        String sid = m.getOrCreateSession("userD");
        m.bumpTurn(sid);
        m.bumpTurn(sid);
        m.noteAttachments(sid, List.of("att1", "att2"));
        assertEquals(0, m.attachmentsTurnsSince(sid));

        m.bumpTurn(sid);
        m.addMessage(sid, new ChatMessage(ChatMessage.Role.USER, "追问", LocalDateTime.now()));
        assertEquals(1, m.attachmentsTurnsSince(sid), "距附着 1 轮");
        // addMessage 已随 persistSession 落 meta（真实流程每轮必有消息写）

        // 重启：窗口状态从 meta sidecar 恢复
        var m2 = new ChatSessionStore(true);
        m2.getOrCreateSession("userD");
        assertEquals(List.of("att1", "att2"), m2.recentAttachments(sid));
        assertEquals(1, m2.attachmentsTurnsSince(sid));

        // 清位后归零
        m2.noteAttachments(sid, List.of());
        assertTrue(m2.recentAttachments(sid).isEmpty());
        assertEquals(Integer.MAX_VALUE, m2.attachmentsTurnsSince(sid));
    }

    @Test
    void searchMessagesAcrossSessionsWithOwnerAndAccountScope(@TempDir Path dir) {
        sandbox(dir);
        var m = new ChatSessionStore(true);
        String s1 = m.getOrCreateSession("searchUser", "A");
        m.addMessage(s1, new ChatMessage(ChatMessage.Role.USER, "茅台估值怎么看",
            LocalDateTime.of(2026, 12, 1, 10, 0)));
        m.addMessage(s1, new ChatMessage(ChatMessage.Role.ASSISTANT, "茅台估值结论：中性",
            List.of(new MessageBlock.ToolResult("c1", "get_valuation_history", "PE 分位 42%", null)),
            LocalDateTime.of(2026, 12, 1, 10, 1)));

        String s2 = m.createSession("searchUser", "A");
        m.addMessage(s2, new ChatMessage(ChatMessage.Role.USER, "别的会话也提到茅台",
            LocalDateTime.of(2026, 12, 2, 9, 0)));

        var hits = m.search("searchUser", "A", "茅台", 10);
        assertTrue(hits.size() >= 3, "正文与工具块摘要都应命中: " + hits);
        assertTrue(hits.stream().anyMatch(h -> h.sessionId().equals(s1)));
        assertTrue(hits.stream().anyMatch(h -> h.sessionId().equals(s2)));
        assertTrue(hits.get(0).timestamp().startsWith("2026-12-02"), "按消息时间倒序");
        assertTrue(hits.stream().anyMatch(h -> h.snippet().contains("茅台")));

        var toolHit = m.search("searchUser", "A", "PE 分位", 10);
        assertFalse(toolHit.isEmpty(), "工具结果摘要应可搜索");
        assertEquals("assistant", toolHit.get(0).role());

        assertTrue(m.search("otherUser", "A", "茅台", 10).isEmpty(), "不能跨用户搜索");
        assertTrue(m.search("searchUser", "B", "茅台", 10).isEmpty(), "不能跨账户搜索");
        assertTrue(m.search("searchUser", "A", "  ", 10).isEmpty(), "空查询不返回");
    }

    @Test
    void clearSessionRemovesMessageAndMetaSidecars(@TempDir Path dir) {
        Path persistDir = sandbox(dir);
        var m = new ChatSessionStore(true);
        String sid = m.getOrCreateSession("clearUser");
        m.addMessage(sid, ChatMessage.user("要删的会话"));
        assertTrue(Files.exists(persistDir.resolve(sid + ".json")));
        assertTrue(Files.exists(persistDir.resolve(sid + ".meta.json")),
            "addMessage 应写 meta sidecar");
        assertFalse(m.allSessionIds().stream().anyMatch(id -> id.endsWith(".meta")),
            "meta sidecar 不能被当成另一个会话 id");

        m.clearSession(sid);
        assertFalse(Files.exists(persistDir.resolve(sid + ".json")));
        assertFalse(Files.exists(persistDir.resolve(sid + ".meta.json")),
            "清空会话应一并删 meta，避免孤儿文件");
    }

    @Test
    void truncateClearsAttachmentWindowAndMemorySnapshot(@TempDir Path dir) {
        sandbox(dir);
        var m = new ChatSessionStore(true);
        String sid = m.getOrCreateSession("truncateUser");
        m.bumpTurn(sid);
        m.noteAttachments(sid, List.of("att-old"));
        m.noteMemorySnapshot(sid, "旧分支记忆");
        m.addMessage(sid, ChatMessage.user("旧问题"));
        m.addMessage(sid, ChatMessage.assistant("旧回答"));
        m.addMessage(sid, ChatMessage.user("要保留的问题"));

        var removed = m.truncateFrom(sid, 1);
        assertEquals(2, removed.size(), "返回被移除的消息供 sidecar 清理");
        assertTrue(m.recentAttachments(sid).isEmpty(), "截断后不能继续注入旧附件");
        assertNull(m.memorySnapshot(sid), "截断后记忆快照应重建");
        assertEquals(1, m.getMessages(sid).size());
    }

    @Test
    void getMessagesReturnsAStableSnapshot(@TempDir Path dir) {
        sandbox(dir);
        var m = new ChatSessionStore(false);
        String sid = m.getOrCreateSession("snapshotUser");
        m.addMessage(sid, ChatMessage.user("第一条"));
        var view = m.getMessages(sid);
        m.addMessage(sid, ChatMessage.assistant("第二条"));
        assertEquals(1, view.size(), "读取方拿到的是快照，不被并发追加影响");
        assertEquals(2, m.getMessages(sid).size());
    }

    @Test
    void rollingWindowStillApplies(@TempDir Path dir) {
        sandbox(dir);
        var m = new ChatSessionStore(true);
        String sessionId = m.getOrCreateSession("userC");
        ChatMessage lastEvicted = null;
        for (int i = 0; i < 120; i++)
            lastEvicted = m.addMessage(sessionId,
                new ChatMessage(ChatMessage.Role.USER, "消息" + i, LocalDateTime.now()));
        assertEquals(100, m.getMessages(sessionId).size(), "滚动窗口上限保持");
        assertNotNull(lastEvicted);
        assertEquals("消息19", lastEvicted.content(), "淘汰消息必须返回给 sidecar 清理方");
    }

    @Test
    void metaWriteFailureIsExposedAsIndependentState(@TempDir Path dir) throws Exception {
        Path sessions = sandbox(dir);
        var m = new ChatSessionStore(true);
        String sid = m.getOrCreateSession("metaUser");
        assertTrue(m.metaPersisted(sid));
        Path blocker = sessions.resolve(sid + ".meta.json.tmp");
        java.nio.file.Files.createDirectories(blocker);
        try {
            m.addMessage(sid, ChatMessage.user("meta-fail"));
            assertFalse(m.metaPersisted(sid), "meta 写失败必须独立暴露为 false");
            assertTrue(m.metaWriteFailedSessions().contains(sid));
        } finally {
            java.nio.file.Files.deleteIfExists(blocker);
        }
        m.addMessage(sid, ChatMessage.user("meta-ok"));
        assertTrue(m.metaPersisted(sid), "后续 meta 写成功后恢复 true");
    }
}
