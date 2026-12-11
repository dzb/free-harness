package com.jujin.harness.app.chat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** truncate 失败不清理 abandon journal，成功后才清理。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ChatTruncateSealTest {

    @TempDir
    Path dir;

    private String prevDataDir;

    @AfterEach
    void clearSandbox() {
        if (prevDataDir == null) System.clearProperty("harness.data.dir");
        else System.setProperty("harness.data.dir", prevDataDir);
    }

    private static ChatAgent agent(ChatSessionStore sessions) {
        return new ChatAgent(null, null, null, null, sessions, null, null, null,
            null, null, null, null, null, null, null, false);
    }

    @Test
    void failedTruncateKeepsJournalAndSuccessfulTruncateSealsIt() throws Exception {
        prevDataDir = System.getProperty("harness.data.dir");
        System.setProperty("harness.data.dir", dir.toString());
        var sessions = new ChatSessionStore(true);
        String sid = sessions.getOrCreateSession("truncateSeal");
        sessions.addMessage(sid, ChatMessage.user("旧问题"));
        sessions.addMessage(sid, ChatMessage.assistant("旧回答"));

        var chat = agent(sessions);
        var seal = chat.journals().abandoned();
        Path journal = dir.resolve("journal.jsonl");
        Files.writeString(journal, "{}\n");
        seal.register(sid, "r1", journal);

        Path sessionsDir = dir.resolve("sessions");
        Path blocker = sessionsDir.resolve(sid + ".json.tmp");
        Files.createDirectories(blocker);
        try {
            var failed = chat.truncateForEditWithResult(sid, "旧问题", null);
            assertTrue(failed.truncated());
            assertFalse(failed.persisted());
            assertTrue(Files.exists(journal), "truncate 落盘失败时不能清理 journal");
            assertTrue(seal.skipped(sid, "r1"));
        } finally {
            Files.deleteIfExists(blocker);
        }

        sessions.addMessage(sid, ChatMessage.user("新问题"));
        sessions.addMessage(sid, ChatMessage.assistant("新回答"));
        var succeeded = chat.truncateForEditWithResult(sid, "新问题", null);
        assertTrue(succeeded.truncated());
        assertTrue(succeeded.persisted());
        assertFalse(Files.exists(journal), "截断成功落盘后应清理 journal");
        assertFalse(seal.skipped(sid, "r1"));
    }
}
