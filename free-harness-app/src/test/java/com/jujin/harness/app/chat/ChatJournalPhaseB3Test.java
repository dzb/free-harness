package com.jujin.harness.app.chat;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.LlmUsage;
import com.jujin.harness.app.goal.GoalStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B3b 补充契约（开发者 ChatJournalServiceTest 之外的边界）：
 * sink false/异常不标记、skip/drop/seal 交互、clear 清 runs+登记、NDJSON 格式与
 * listener 透传、ChatAgent truncate/clearSession 委托不回归。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ChatJournalPhaseB3Test {

    @TempDir
    Path dir;

    private String previousDataDir;

    @AfterEach
    void restoreDataDir() {
        if (previousDataDir == null) System.clearProperty("harness.data.dir");
        else System.setProperty("harness.data.dir", previousDataDir);
    }

    @Test
    void sinkFalseKeepsJournalUnmarkedAndRecoverable() throws Exception {
        var journals = new ChatJournalService(dir);
        var journal = journals.start("s1", "u1", "分析");
        assertNotNull(journal);
        Path file = journal.file();

        var first = new AtomicInteger();
        journals.recover("s1", r -> {
            first.incrementAndGet();
            return false;
        });
        assertEquals(1, first.get(), "sink 会被询问一次");
        assertFalse(Files.readString(file, StandardCharsets.UTF_8).contains("\"status\":\"recovered\""),
            "sink 失败不得先写恢复标记");

        var second = new AtomicInteger();
        journals.recover("s1", r -> {
            second.incrementAndGet();
            return true;
        });
        assertEquals(1, second.get(), "下一次仍可恢复");
        assertEquals(0, recoverCount(journals, "s1"), "成功恢复后补标记，不再重复");
    }

    @Test
    void sinkExceptionPropagatesWithoutMarkingThenRecovers() throws Exception {
        var journals = new ChatJournalService(dir);
        var journal = journals.start("s1", "u1", "分析");
        assertNotNull(journal);

        assertThrows(IllegalStateException.class, () ->
            journals.recover("s1", r -> {
                throw new IllegalStateException("sink boom");
            }));
        assertFalse(Files.readString(journal.file(), StandardCharsets.UTF_8)
            .contains("\"status\":\"recovered\""), "sink 抛异常不得留下恢复标记");

        assertEquals(1, recoverCount(journals, "s1"), "异常后 journal 不丢，仍可恢复一次");
        assertEquals(0, recoverCount(journals, "s1"));
    }

    @Test
    void abandonSkipDropAndSealInteraction() throws Exception {
        var journals = new ChatJournalService(dir);
        var journal = journals.start("s1", "u1", "分析");
        String runId = journal.runId();
        journals.finish(journal, "s1", false);
        journals.finish(journal, "s1", true);   // abandon 后再 finish(true) 必须幂等，不写 end

        assertTrue(journals.skipped("s1", runId));
        assertEquals(0, recoverCount(journals, "s1"), "同进程已 abandon 不恢复");
        assertFalse(journalText(journal).contains("\"status\":\"closed\""),
            "abandon 后 finish(true) 不得补写 end");

        journals.drop("s1");
        assertFalse(journals.skipped("s1", runId), "drop 只丢登记");
        assertTrue(Files.exists(journal.file()), "drop 不删文件");
        assertEquals(1, recoverCount(journals, "s1"), "drop 后同进程恢复可见");
        assertEquals(0, recoverCount(journals, "s1"));

        var second = journals.start("s1", "u1", "再来");
        journals.finish(second, "s1", false);
        journals.seal("s1");
        assertFalse(Files.exists(second.file()), "seal 删除遗留 journal");
        assertFalse(journals.skipped("s1", second.runId()));
        assertEquals(0, recoverCount(journals, "s1"));
    }

    @Test
    void sealAndClearAreScopedPerSession() throws Exception {
        var journals = new ChatJournalService(dir);
        var s1 = journals.start("s1", "u1", "一");
        var s2 = journals.start("s2", "u2", "二");
        journals.finish(s1, "s1", false);
        journals.finish(s2, "s2", false);

        journals.seal("s1");
        assertFalse(Files.exists(s1.file()));
        assertTrue(Files.exists(s2.file()), "seal(s1) 不得动 s2");
        assertTrue(journals.skipped("s2", s2.runId()));

        Path nested = dir.resolve("runs").resolve("s1").resolve("nested");
        Files.createDirectories(nested);
        Files.writeString(nested.resolve("x.jsonl"), "{}\n");
        var third = journals.start("s1", "u1", "三");
        journals.finish(third, "s1", false);

        journals.clear("s1");
        assertFalse(Files.exists(dir.resolve("runs").resolve("s1")), "clear 递归删除 runs/{sid}");
        assertFalse(journals.skipped("s1", third.runId()), "clear 同时丢 abandon 登记");
        assertTrue(Files.exists(dir.resolve("runs").resolve("s2")), "clear 不得动其它会话");

        journals.clear(null);
        journals.clear("");
        journals.clear("missing");
    }

    @Test
    void journalFileFormatAndListenerForwardingAreStable() throws Exception {
        var journals = new ChatJournalService(dir);
        var journal = journals.start("s1", "u1", "查茅台");
        assertNotNull(journal);
        assertTrue(journal.file().getFileName().toString()
            .matches("r-\\d+-[0-9a-f]{8}\\.jsonl"), journal.file().toString());

        var deltas = new AtomicInteger();
        var tools = new AtomicInteger();
        var usages = new AtomicInteger();
        var wrapped = journals.wrap(journal, new ChatAgent.ChatListener() {
            @Override public void onToolUse(AgentRunner.ToolUse use) { tools.incrementAndGet(); }
            @Override public void onDelta(String delta) { deltas.incrementAndGet(); }
            @Override public void onUsage(LlmUsage usage) { usages.incrementAndGet(); }
        });
        wrapped.onDelta("部分");
        wrapped.onToolUse(new AgentRunner.ToolUse("get_quote", "{}", "ok", 5,
            AgentRunner.ToolUse.Status.OK, null));
        wrapped.onUsage(new LlmUsage(100, 50, 20));
        journals.finish(journal, "s1", true);

        assertEquals(1, deltas.get());
        assertEquals(1, tools.get());
        assertEquals(1, usages.get(), "usage 必须透传给 delegate");

        var lines = Files.readAllLines(journal.file(), StandardCharsets.UTF_8);
        assertTrue(lines.size() >= 5, "start+delta+tool+usage+end: " + lines);
        for (String line : lines) {
            if (!line.isBlank()) assertNotNull(JsonUtils.parseObject(line), "必须是合法 NDJSON: " + line);
        }
        var start = JsonUtils.parseObject(lines.get(0));
        assertEquals("start", start.getString("t"));
        assertEquals("s1", start.getString("sessionId"));
        assertEquals("u1", start.getString("userId"));
        assertEquals("查茅台", start.getString("message"));
        assertEquals(journal.runId(), start.getString("runId"));
        var end = JsonUtils.parseObject(lines.get(lines.size() - 1));
        assertEquals("end", end.getString("t"));
        assertEquals("closed", end.getString("status"));
    }

    @Test
    void nullAndBlankInputsAreSafe() throws Exception {
        var noDir = new ChatJournalService(null);
        assertNull(noDir.start("s1", "u", "m"));
        ChatAgent.ChatListener listener = new ChatAgent.ChatListener() {
            @Override public void onToolUse(AgentRunner.ToolUse use) { }
        };
        assertSame(listener, noDir.wrap(null, listener));
        noDir.finish(null, "s1", false);
        noDir.recover(null, r -> {
            fail("null session 不应触发恢复");
            return false;
        });
        noDir.recover("s1", r -> {
            fail("null sessionsDir 不应触发恢复");
            return false;
        });
        noDir.seal(null);
        noDir.drop(null);
        noDir.clear(null);

        var journals = new ChatJournalService(dir);
        assertNull(journals.start(null, "u", "m"));
        assertNull(journals.start("", "u", "m"));
        assertNull(journals.start("../escape", "u", "m"));
    }

    // ── ChatAgent 集成（最小构造 + 沙箱）───────────────────────────

    @Test
    void chatAgentTruncateAndClearDelegateToJournalService() throws Exception {
        previousDataDir = System.getProperty("harness.data.dir");
        System.setProperty("harness.data.dir", dir.toString());
        var sessions = new ChatSessionStore(true);
        String sid = sessions.getOrCreateSession("journalDelegate");
        sessions.addMessage(sid, ChatMessage.user("旧问题"));
        sessions.addMessage(sid, ChatMessage.assistant("旧回答"));
        var chat = agent(sessions);

        // 落盘失败：journal 保留且仍处于 skipped。
        var first = chat.journals().start(sid, "u1", "旧问题");
        assertNotNull(first);
        chat.journals().finish(first, sid, false);
        Path blocker = com.jujin.harness.kernel.DataLayout.sessionsDir()
            .resolve(sid + ".json.tmp");
        Files.createDirectories(blocker);
        try {
            var failed = chat.truncateForEditWithResult(sid, "旧问题", null);
            assertTrue(failed.truncated());
            assertFalse(failed.persisted());
            assertTrue(Files.exists(first.file()), "truncate 落盘失败不得 seal journal");
            assertTrue(chat.journals().skipped(sid, first.runId()));
        } finally {
            Files.deleteIfExists(blocker);
        }

        // 落盘成功：删掉旧 journal，再走成功路径必须 seal。
        sessions.addMessage(sid, ChatMessage.user("新问题"));
        sessions.addMessage(sid, ChatMessage.assistant("新回答"));
        var second = chat.journals().start(sid, "u1", "新问题");
        assertNotNull(second);
        chat.journals().finish(second, sid, false);
        var ok = chat.truncateForEditWithResult(sid, "新问题", null);
        assertTrue(ok.persisted());
        assertFalse(Files.exists(second.file()), "成功截断必须 seal 删除 journal");
        assertFalse(chat.journals().skipped(sid, second.runId()));

        // clearSession：删除 runs/{sid} 与 abandon 登记。
        var third = chat.journals().start(sid, "u1", "再来");
        assertNotNull(third);
        chat.journals().finish(third, sid, false);
        chat.clearSession(sid);
        assertFalse(Files.exists(com.jujin.harness.kernel.DataLayout.sessionsDir()
            .resolve("runs").resolve(sid)), "clearSession 必须清 runs 目录");
        assertFalse(chat.journals().skipped(sid, third.runId()), "clearSession 必须清 abandon 登记");
    }

    private static ChatAgent agent(ChatSessionStore sessions) {
        return new ChatAgent(null, null, null, null, sessions, null, null, null,
            null, null, null, null, null, new GoalStore(), null, true);
    }

    private static int recoverCount(ChatJournalService journals, String sessionId) {
        var count = new AtomicInteger();
        journals.recover(sessionId, r -> {
            count.incrementAndGet();
            return true;
        });
        return count.get();
    }

    private static String journalText(ChatRunJournal journal) throws Exception {
        return Files.readString(journal.file(), StandardCharsets.UTF_8);
    }
}
