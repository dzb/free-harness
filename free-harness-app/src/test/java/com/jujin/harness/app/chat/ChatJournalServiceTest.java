package com.jujin.harness.app.chat;

import com.jujin.harness.agent.runner.AgentRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** journal 生命周期：收尾/恢复过滤/封存/清理/空目录 no-op/listener 透传。 */
class ChatJournalServiceTest {

    @Test
    void finishPersistedClosesAndIsNotRecovered(@TempDir Path dir) {
        var journals = new ChatJournalService(dir);
        var journal = journals.start("s1", "u1", "hi");
        assertNotNull(journal);

        journals.finish(journal, "s1", true);

        assertTrue(ChatRunJournal.recover(dir, "s1").isEmpty(), "已结束的 journal 不恢复");
        assertFalse(journals.skipped("s1", journal.runId()));
    }

    @Test
    void finishNotPersistedIsRecoveredOnlyByNewProcess(@TempDir Path dir) {
        var journals = new ChatJournalService(dir);
        var journal = journals.start("s1", "u1", "hi");
        String runId = journal.runId();

        journals.finish(journal, "s1", false);

        assertTrue(journals.skipped("s1", runId), "未落盘登记 abandon");
        assertTrue(Files.exists(journal.file()), "保留无 end 的 journal 给下次进程");

        var sameProcess = new AtomicInteger();
        journals.recover("s1", r -> {
            sameProcess.incrementAndGet();
            return true;
        });
        assertEquals(0, sameProcess.get(), "同进程已 abandon 的 run 不恢复");

        var nextProcess = new ChatJournalService(dir);   // 新进程 = 新 seal 登记
        var recovered = new AtomicInteger();
        nextProcess.recover("s1", r -> {
            assertEquals(runId, r.runId());
            recovered.incrementAndGet();
            return true;
        });
        assertEquals(1, recovered.get(), "新进程恢复未收尾运行");
        assertTrue(ChatRunJournal.recover(dir, "s1").isEmpty(), "sink true 后补 end");
    }

    @Test
    void sealDeletesAbandonedJournal(@TempDir Path dir) {
        var journals = new ChatJournalService(dir);
        var journal = journals.start("s1", "u1", "hi");
        journals.finish(journal, "s1", false);
        assertTrue(journals.skipped("s1", journal.runId()));

        journals.seal("s1");

        assertFalse(journals.skipped("s1", journal.runId()));
        assertFalse(Files.exists(journal.file()), "seal 删除遗留 journal");
        assertTrue(ChatRunJournal.recover(dir, "s1").isEmpty());
    }

    @Test
    void clearRemovesRunsAndRegistrations(@TempDir Path dir) {
        var journals = new ChatJournalService(dir);
        var journal = journals.start("s1", "u1", "hi");
        journals.finish(journal, "s1", false);

        journals.clear("s1");

        assertFalse(Files.exists(dir.resolve("runs").resolve("s1")), "清空会话删除运行日志");
        assertFalse(journals.skipped("s1", journal.runId()));
    }

    @Test
    void nullSessionsDirIsSafeNoOp() {
        var journals = new ChatJournalService(null);
        assertNull(journals.start("s1", "u1", "hi"));

        ChatAgent.ChatListener listener = new ChatAgent.ChatListener() {
            @Override public void onToolUse(AgentRunner.ToolUse use) { }
        };
        assertSame(listener, journals.wrap(null, listener));

        journals.finish(null, "s1", false);
        journals.recover("s1", r -> {
            fail("null sessionsDir 不应触发恢复");
            return false;
        });
        journals.seal("s1");
        journals.drop("s1");
        journals.clear("s1");
        assertFalse(journals.skipped("s1", "r"));
    }

    @Test
    void wrapForwardsListenerEvents(@TempDir Path dir) {
        var journals = new ChatJournalService(dir);
        var journal = journals.start("s1", "u1", "hi");
        var deltas = new AtomicInteger();
        var tools = new AtomicInteger();
        var delegate = new ChatAgent.ChatListener() {
            @Override public void onToolUse(AgentRunner.ToolUse use) { tools.incrementAndGet(); }
            @Override public void onDelta(String delta) { deltas.incrementAndGet(); }
        };

        var wrapped = journals.wrap(journal, delegate);
        wrapped.onDelta("增量");
        wrapped.onToolUse(new AgentRunner.ToolUse("get_quote", "{}", "ok", 5,
            AgentRunner.ToolUse.Status.OK));
        journals.finish(journal, "s1", true);

        assertEquals(1, deltas.get());
        assertEquals(1, tools.get());
    }
}
