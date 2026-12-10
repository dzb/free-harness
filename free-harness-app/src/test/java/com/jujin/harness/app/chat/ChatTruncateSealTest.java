package com.jujin.harness.app.chat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** truncate 失败不清理 abandon journal，成功后才清理。 */
class ChatTruncateSealTest {

    @TempDir
    Path dir;

    @AfterEach
    void clearSandbox() {
        System.clearProperty("harness.data.dir");
    }

    private static ChatAgent agent(ChatSessionStore sessions) {
        return new ChatAgent(null, null, null, null, sessions, null, null, null,
            null, null, null, null, null, null, null, false);
    }

    @Test
    void failedTruncateKeepsJournalAndSuccessfulTruncateSealsIt() throws Exception {
        System.setProperty("harness.data.dir", dir.toString());
        var sessions = new ChatSessionStore(true);
        String sid = sessions.getOrCreateSession("truncateSeal");
        sessions.addMessage(sid, ChatMessage.user("旧问题"));
        sessions.addMessage(sid, ChatMessage.assistant("旧回答"));

        var chat = agent(sessions);
        var field = ChatAgent.class.getDeclaredField("abandonedJournals");
        field.setAccessible(true);
        var seal = (AbandonedJournalSeal) field.get(chat);
        Path journal = dir.resolve("journal.jsonl");
        Files.writeString(journal, "{}\n");
        seal.register(sid, "r1", journal);

        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews()
            .contains("posix"));
        Path sessionsDir = dir.resolve("sessions");
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(sessionsDir);
        try {
            Files.setPosixFilePermissions(sessionsDir,
                PosixFilePermissions.fromString("r-x------"));
            var failed = chat.truncateForEditWithResult(sid, "旧问题", null);
            assertTrue(failed.truncated());
            assertFalse(failed.persisted());
            assertTrue(Files.exists(journal), "truncate 落盘失败时不能清理 journal");
            assertTrue(seal.skipped(sid, "r1"));
        } finally {
            Files.setPosixFilePermissions(sessionsDir, original);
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
