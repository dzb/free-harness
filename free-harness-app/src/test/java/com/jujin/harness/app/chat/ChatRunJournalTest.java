package com.jujin.harness.app.chat;

import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.LlmUsage;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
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
        java.nio.file.Files.writeString(file,
            "{\"t\":\"delta\",\"text\":\"保留内容\"}\n"
                + "{\"t\":\"tool\",\"tool\":\"get_quote\",\"result\":\"ok\"}\n",
            StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        // 模拟崩溃留下的半行：没有换行，也不是合法 JSON。
        java.nio.file.Files.writeString(file, "{\"t\":\"delta\",\"text\":\"unfinished",
            StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        var first = ChatRunJournal.recover(dir, "sess_6");
        assertEquals(1, first.size(), "半行之前的内容仍应恢复");
        assertTrue(first.get(0).text().contains("保留内容"), first.get(0).text());
        assertTrue(first.get(0).tools().get(0).contains("get_quote"), first.get(0).tools().toString());
        assertTrue(ChatRunJournal.recover(dir, "sess_6").isEmpty(),
            "半行尾部必须先截断再补 end:recovered，不能每次加载都重复恢复");
    }

    @Test
    void validTailWithoutNewlineKeepsContent() throws Exception {
        var journal = ChatRunJournal.start(dir, "sess_7", "local", "分析");
        assertNotNull(journal);
        Path file;
        try (var files = java.nio.file.Files.list(dir.resolve("runs").resolve("sess_7"))) {
            file = files.filter(p -> p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
        }
        var channelField = ChatRunJournal.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        try (var ch = (FileChannel) channelField.get(journal)) {
            ch.close();
        }
        java.nio.file.Files.writeString(file, "{\"t\":\"delta\",\"text\":\"tail-kept\"}",
            StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        var recovered = ChatRunJournal.recover(dir, "sess_7");
        assertEquals(1, recovered.size());
        assertTrue(recovered.get(0).text().contains("tail-kept"));
        String raw = java.nio.file.Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(raw.contains("tail-kept\"}\n{"),
            "无换行的完整行追加标记前应补一个换行: " + raw);
    }

    @Test
    void markerWriteFailureDoesNotReturnRecovered() throws Exception {
        var journal = ChatRunJournal.start(dir, "sess_8", "local", "分析");
        assertNotNull(journal);
        Path file;
        try (var files = java.nio.file.Files.list(dir.resolve("runs").resolve("sess_8"))) {
            file = files.filter(p -> p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
        }
        var channelField = ChatRunJournal.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        try (var ch = (FileChannel) channelField.get(journal)) {
            ch.close();
        }
        boolean posix = file.getFileSystem().supportedFileAttributeViews().contains("posix");
        Set<PosixFilePermission> original = posix
            ? java.nio.file.Files.getPosixFilePermissions(file) : null;
        try {
            if (posix) {
                java.nio.file.Files.setPosixFilePermissions(file,
                    PosixFilePermissions.fromString("r--------"));
            } else {
                // Windows: 只读属性阻止 APPEND 写恢复标记，走 .marker-failed 归档分支
                java.nio.file.Files.setAttribute(file, "dos:readonly", true);
            }
            assertTrue(ChatRunJournal.recover(dir, "sess_8").isEmpty(),
                "恢复标记写失败时不能返回恢复内容");
            assertTrue(ChatRunJournal.recover(dir, "sess_8").isEmpty(),
                "标记写失败不得导致下一次加载再次恢复");
        } finally {
            if (java.nio.file.Files.exists(file)) {
                if (posix) java.nio.file.Files.setPosixFilePermissions(file, original);
                else java.nio.file.Files.setAttribute(file, "dos:readonly", false);
            }
        }
    }

    @Test
    void recoverySinkSuccessMarksJournal() {
        var journal = ChatRunJournal.start(dir, "sess_10", "local", "分析");
        assertNotNull(journal);
        var recovered = ChatRunJournal.recover(dir, "sess_10", r -> true);
        assertEquals(1, recovered.size());
        assertTrue(ChatRunJournal.recover(dir, "sess_10").isEmpty(),
            "sink 确认落盘后必须写标记并停止重复恢复");
    }

    @Test
    void recoverySinkRunsBeforeJournalMark() throws Exception {
        var journal = ChatRunJournal.start(dir, "sess_9", "local", "分析");
        assertNotNull(journal);
        Path file;
        try (var files = java.nio.file.Files.list(dir.resolve("runs").resolve("sess_9"))) {
            file = files.filter(p -> p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
        }
        var channelField = ChatRunJournal.class.getDeclaredField("channel");
        channelField.setAccessible(true);
        try (var ch = (FileChannel) channelField.get(journal)) {
            ch.close();
        }

        var first = ChatRunJournal.recover(dir, "sess_9", r -> {
            try {
                assertFalse(java.nio.file.Files.readString(file, StandardCharsets.UTF_8)
                    .contains("\"status\":\"recovered\""),
                    "恢复消息落盘前不得先写 journal 标记");
            } catch (Exception e) {
                fail(e);
            }
            return false;
        });
        assertTrue(first.isEmpty(), "sink 未确认落盘时不能返回恢复内容");
        assertFalse(java.nio.file.Files.readString(file, StandardCharsets.UTF_8)
            .contains("\"status\":\"recovered\""));

        var second = ChatRunJournal.recover(dir, "sess_9");
        assertEquals(1, second.size(), "sink 失败后仍应允许下次恢复");
        assertTrue(ChatRunJournal.recover(dir, "sess_9").isEmpty(),
            "成功恢复后必须补标记，避免重复恢复");
    }

    @Test
    void abandonedJournalRemainsRecoverable() {
        var journal = ChatRunJournal.start(dir, "sess_11", "local", "分析");
        assertNotNull(journal);
        journal.abandon("final message not persisted");
        assertEquals(1, ChatRunJournal.recover(dir, "sess_11").size(),
            "放弃收尾不能写 end，必须允许下一次恢复");
        assertTrue(ChatRunJournal.recover(dir, "sess_11").isEmpty(),
            "恢复后补标记，不能重复");
    }

    @Test
    void suspendedFinishWritesSuspendedAndIsNotRecovered() throws Exception {
        var service = new ChatJournalService(dir);
        var journal = service.start("sess_12b", "local", "分析");
        assertNotNull(journal);
        service.finish(journal, "sess_12b", true, true);
        Path file;
        try (var files = java.nio.file.Files.list(dir.resolve("runs").resolve("sess_12b"))) {
            file = files.filter(p -> p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
        }
        var text = java.nio.file.Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(text.contains("\"status\":\"suspended\""), "挂起应写 end:suspended: " + text);
        assertTrue(ChatRunJournal.recover(dir, "sess_12b").isEmpty(),
            "end:suspended 不应作为崩溃中断恢复");
    }

    @Test
    void lateDeltaContainingEndSubstringCannotBypassFinishedGuard() throws Exception {
        var journal = ChatRunJournal.start(dir, "sess_12", "local", "分析");
        assertNotNull(journal);
        journal.finish("closed");
        journal.wrap(new ChatAgent.ChatListener() {
            @Override public void onToolUse(AgentRunner.ToolUse use) { }
        }).onDelta("late-evil \"end\"");
        Path file;
        try (var files = java.nio.file.Files.list(dir.resolve("runs").resolve("sess_12"))) {
            file = files.filter(p -> p.toString().endsWith(".jsonl")).findFirst().orElseThrow();
        }
        var text = java.nio.file.Files.readString(file, StandardCharsets.UTF_8);
        assertFalse(text.contains("late-evil"), "收尾后迟到 delta 不得因正文含 end 子串写入: " + text);
    }

    @Test
    void noPersistenceRootIsSafe() {
        assertNull(ChatRunJournal.start(null, "s", "u", "m"));
        assertTrue(ChatRunJournal.recover(null, "s").isEmpty());
        assertTrue(ChatRunJournal.recover(dir, "missing").isEmpty());
    }
}
