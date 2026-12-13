package com.jujin.harness.kernel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** writePrivate：0600、不跟随预置 tmp symlink。 */
class AtomicWriteTest {

    @TempDir
    Path dir;

    @Test
    void writePrivateWritesContent() throws Exception {
        Path target = dir.resolve("secret.json");
        AtomicWrite.writePrivate(target, "{\"k\":\"v\"}");
        assertEquals("{\"k\":\"v\"}", Files.readString(target));
        try {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(target));
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX
        }
    }

    @Test
    void presetTmpSymlinkIsNotFollowed() throws Exception {
        Path outside = dir.resolve("outside.txt");
        Files.writeString(outside, "ORIGINAL", StandardCharsets.UTF_8);
        Path target = dir.resolve("secret.json");
        Path tmp = dir.resolve("secret.json.tmp");
        try {
            Files.createSymbolicLink(tmp, outside);
        } catch (UnsupportedOperationException e) {
            return;   // 文件系统不支持 symlink
        }

        AtomicWrite.writePrivate(target, "NEW");

        assertEquals("ORIGINAL", Files.readString(outside), "tmp symlink 不得把内容写到外部");
        assertEquals("NEW", Files.readString(target));
        assertFalse(Files.isSymbolicLink(tmp), "预置 tmp symlink 应被删除");
    }
}
