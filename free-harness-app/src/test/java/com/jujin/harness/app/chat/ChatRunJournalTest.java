package com.jujin.harness.app.chat;

import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.LlmUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 运行旁路日志：落盘/委托、崩溃恢复、重复恢复去重。 */
class ChatRunJournalTest {

    @TempDir
    Path dir;

    @Test
    void completedRunIsNotRecoveredAndListenerIsDelegated() {
        var journal = ChatRunJournal.start(dir, "sess_1", "local", "查一下茅台");
        assertNotNull(journal);
        var deltas = new AtomicInteger();
        var tools = new AtomicInteger();
        var usage = new AtomicInteger();
        var listener = journal.wrap(new ChatAgent.ChatListener() {
            @Override public void onToolUse(AgentRunner.ToolUse use) { tools.incrementAndGet(); }
            @Override public void onDelta(String delta) { deltas.incrementAndGet(); }
            @Override public void onUsage(LlmUsage u) { usage.incrementAndGet(); }
        });
        listener.onDelta("茅台");
        listener.onToolUse(new AgentRunner.ToolUse("get_quote", "{}", "ok", 3,
            AgentRunner.ToolUse.Status.OK, null));
        listener.onUsage(new LlmUsage(100, 50, 20));
        journal.finish("closed");

        assertEquals(1, deltas.get());
        assertEquals(1, tools.get());
        assertEquals(1, usage.get());
        assertTrue(ChatRunJournal.recover(dir, "sess_1").isEmpty(), "已收尾运行不恢复");
    }

    @Test
    void interruptedRunRecoversOnceAndMarksJournal() {
        var journal = ChatRunJournal.start(dir, "sess_2", "local", "分析");
        assertNotNull(journal);
        var listener = journal.wrap(null);
        for (int i = 0; i < 8; i++) listener.onDelta("部分内容" + i + "。");
        listener.onToolUse(new AgentRunner.ToolUse("get_kline", "{\"code\":\"600519\"}",
            "拿到日线", 5, AgentRunner.ToolUse.Status.OK, null));

        var recovered = ChatRunJournal.recover(dir, "sess_2");
        assertEquals(1, recovered.size());
        assertTrue(recovered.get(0).text().contains("部分内容7"));
        assertTrue(recovered.get(0).tools().get(0).contains("get_kline"));
        assertTrue(ChatRunJournal.recover(dir, "sess_2").isEmpty(),
            "恢复后补写 end:recovered，不得重复恢复");
        journal.finish("closed");
    }

    @Test
    void interruptBitDoesNotLoseJournalEnd() {
        var journal = ChatRunJournal.start(dir, "sess_3", "local", "分析");
        assertNotNull(journal);
        Thread.currentThread().interrupt();
        try {
            journal.finish("closed");
            assertTrue(Thread.currentThread().isInterrupted(),
                "写日志只临时清中断位，完成后恢复");
        } finally {
            Thread.interrupted();
        }
        assertTrue(ChatRunJournal.recover(dir, "sess_3").isEmpty(),
            "已收尾日志必须能写 end，不能重复恢复");
    }

    @Test
    void closedChannelIsReopenedForJournalEnd() throws Exception {
        var journal = ChatRunJournal.start(dir, "sess_4", "local", "分析");
        assertNotNull(journal);
        // 模拟中断恰好落在 write 中途：InterruptibleChannel 被永久关闭。
        var channelField = ChatRunJournal.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        try (var ch = (FileChannel) channelField.get(journal)) {
            ch.close();
        }
        journal.finish("closed");
        assertTrue(ChatRunJournal.recover(dir, "sess_4").isEmpty(),
            "channel 被中断关闭后必须重开写 end，不能留下幽灵中断");
    }

    @Test
    void failedEndKeepsFinishRetryable() throws Exception {
        var journal = ChatRunJournal.start(dir, "sess_5", "local", "分析");
        assertNotNull(journal);
        Path runDir = dir.resolve("runs").resolve("sess_5");
        Path file;
        try (var files = java.nio.file.Files.list(runDir)) {
            file = files.filter(p -> p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
        }
        // 模拟收尾时底层写失败：关闭 channel 并让 reopen 暂时失败。
        var channelField = ChatRunJournal.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        try (var ch = (FileChannel) channelField.get(journal)) {
            ch.close();
        }
        java.nio.file.Files.delete(file);
        java.nio.file.Files.delete(runDir);
        journal.finish("closed");   // 第一次 end 写失败，finished 必须保持 false
        java.nio.file.Files.createDirectories(runDir);
        java.nio.file.Files.writeString(file, "{\"t\":\"start\"}\n");
        journal.finish("closed");   // 第二次必须补写 end

        assertTrue(ChatRunJournal.recover(dir, "sess_5").isEmpty(),
            "end 写失败后再次 finish 必须能补写，不能永久留下未收尾日志");
    }

    @Test
    void partialTailIsTruncatedAndRecoveredOnce() throws Exception {
        var journal = ChatRunJournal.start(dir, "sess_6", "local", "分析");
        assertNotNull(journal);
        Path runDir = dir.resolve("runs").resolve("sess_6");
        Path file;
        try (var files = java.nio.file.Files.list(runDir)) {
            file = files.filter(p -> p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
        }
        var channelField = ChatRunJournal.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        try (var ch = (FileChannel) channelField.get(journal)) {
            ch.close();
        }
        // 模拟崩溃留下的半行：没有换行，也不是合法 JSON。
        java.nio.file.Files.writeString(file, "{\"t\":\"delta\",\"text\":\"unfinished",
            StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        var first = ChatRunJournal.recover(dir, "sess_6");
        assertEquals(1, first.size(), "半行之前的内容仍应恢复");
        assertTrue(ChatRunJournal.recover(dir, "sess_6").isEmpty(),
            "半行尾部必须先截断再补 end:recovered，不能每次加载都重复恢复");
    }

    @Test
    void noPersistenceRootIsSafe() {
        assertNull(ChatRunJournal.start(null, "s", "u", "m"));
        assertTrue(ChatRunJournal.recover(null, "s").isEmpty());
        assertTrue(ChatRunJournal.recover(dir, "missing").isEmpty());
    }
}
