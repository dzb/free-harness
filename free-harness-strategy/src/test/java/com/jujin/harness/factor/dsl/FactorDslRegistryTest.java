package com.jujin.harness.factor.dsl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 注册表：版本/状态机/冲突/sourceHash/get/list/0600。 */
class FactorDslRegistryTest {

    @TempDir
    Path dir;

    private static final String SRC = """
        factor my_factor {
            description: "d";
            value: close;
        }
        """;

    private FactorDslRegistry reg() { return new FactorDslRegistry(dir); }

    @Test
    void createDraftVersionHashAndPermissions() throws Exception {
        var r = reg();
        var out = r.createDraft("my_factor", "名字", "描述", SRC, List.of("tag1"), "local");
        assertTrue(out.ok(), out.message());
        assertEquals(1, out.artifact().version());
        assertEquals(DslStatus.DRAFT, out.artifact().status());
        assertTrue(out.artifact().sourceHash().startsWith("sha256:"));
        assertEquals(FactorDslRegistry.hash(SRC), out.artifact().sourceHash(),
            "sourceHash 必须基于规范化源码稳定");

        Path file = dir.resolve("custom/my_factor/v1.json");
        assertTrue(Files.exists(file));
        try {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file), "因子文件必须 0600");
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(dir.resolve("registry.json")), "registry 必须 0600");
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX
        }
    }

    @Test
    void duplicateIdConflictsAndVersionIncrementsAfterDelete() {
        var r = reg();
        assertTrue(r.createDraft("my_factor", "n", "", SRC, List.of(), "u").ok());
        var dup = r.createDraft("my_factor", "n", "", SRC, List.of(), "u");
        assertFalse(dup.ok());
        assertEquals("CONFLICT", dup.code());

        assertTrue(r.delete("my_factor", 1).ok());
        var v2 = r.createDraft("my_factor", "n2", "", SRC, List.of(), "u");
        assertTrue(v2.ok(), v2.message());
        assertEquals(2, v2.artifact().version());
        assertEquals(2, r.get("my_factor", null).version());
        assertEquals(1, r.get("my_factor", 1).version());
        assertTrue(r.resolve("custom:my_factor@2").ref().endsWith("my_factor@2"));
    }

    @Test
    void stateMachineAndDeleteProtection() {
        var r = reg();
        r.createDraft("my_factor", "n", "", SRC, List.of(), "u");

        assertFalse(r.publish("my_factor", 1).ok(), "draft 不能直接 publish");
        assertTrue(r.markValidated("my_factor", 1, "val-1").ok());
        assertEquals(DslStatus.VALIDATED, r.get("my_factor", 1).status());
        assertTrue(r.publish("my_factor", 1).ok());
        assertFalse(r.delete("my_factor", 1).ok(), "published 不能 delete");
        assertTrue(r.deprecate("my_factor", 1, "reason", "custom:x@1").ok());
        assertEquals("reason", r.get("my_factor", 1).deprecationReason());
        assertTrue(r.retire("my_factor", 1).ok());
        assertFalse(r.publish("my_factor", 1).ok(), "retired 不能再发布");
    }

    @Test
    void restoreFlowAndDeprecatedRepublish() {
        var r = reg();
        r.createDraft("my_factor", "n", "", SRC, List.of(), "u");
        assertTrue(r.markValidated("my_factor", 1, "v1").ok());
        assertTrue(r.publish("my_factor", 1).ok());
        assertTrue(r.disable("my_factor", 1).ok());
        assertEquals(DslStatus.DISABLED, r.get("my_factor", 1).status());
        var restored = r.restore("my_factor", 1, "v2");
        assertTrue(restored.ok(), restored.message());
        assertEquals(DslStatus.PUBLISHED, r.get("my_factor", 1).status());
        assertEquals("v2", r.get("my_factor", 1).validationId());
        assertFalse(r.restore("my_factor", 1, " ").ok(), "restore 必须有 validationId");

        // deprecated → 重新发布（reviewer 要求）
        assertTrue(r.deprecate("my_factor", 1, "old", "custom:x@1").ok());
        var republish = r.publish("my_factor", 1);
        assertTrue(republish.ok(), "deprecated 应可重新 publish: " + republish.message());
        assertEquals(DslStatus.PUBLISHED, r.get("my_factor", 1).status());
    }

    @Test
    void corruptRegistryIsNotSilentlyOverwritten() throws Exception {
        var r = reg();
        assertTrue(r.createDraft("my_factor", "n", "", SRC, List.of(), "u").ok());
        Path registry = dir.resolve("registry.json");
        String sentinel = "{this-is-corrupt-registry";
        Files.writeString(registry, sentinel);

        var other = r.createDraft("other_factor", "n", "",
            "factor other_factor { value: open; }", List.of(), "u");
        String after = Files.readString(registry);
        assertTrue(!other.ok() || after.contains("my_factor"),
            "损坏索引不得被静默覆盖丢失旧因子: create=" + other.message()
                + " file=" + after);
        assertFalse(after.equals(sentinel) && other.ok(),
            "成功 create 后应重建包含旧条目的索引，而不是丢弃");
    }

    @Test
    void listFiltersTagStatusAndLimit() {
        var r = reg();
        r.createDraft("f_one", "n", "", "factor f_one { value: close; }",
            List.of("alpha"), "u");
        r.createDraft("f_two", "n", "", "factor f_two { value: open; }",
            List.of("beta"), "u");

        assertEquals(2, r.list(null, null, null).size());
        assertEquals(2, r.list("draft", null, null).size());
        assertEquals(1, r.list(null, "alpha", null).size());
        assertEquals(1, r.list(null, null, 1).size());
        assertTrue(r.list(null, null, 999).size() <= 100, "limit 有界");
    }

    @Test
    void invalidIdAndSourceMismatchRejected() {
        var r = reg();
        assertEquals("INVALID_ARGUMENT",
            r.createDraft("Bad-ID", "n", "", SRC, List.of(), "u").code());
        assertEquals("INVALID_ARGUMENT",
            r.createDraft("other", "n", "", SRC, List.of(), "u").code());
        assertEquals("PARSE_ERROR",
            r.createDraft("bad", "n", "", "factor bad { value: ; }", List.of(), "u").code());
    }

    @Test
    void corruptRegistryWithoutArtifactsFailsClosedForReads() throws Exception {
        var r = reg();
        Path registry = dir.resolve("registry.json");
        String sentinel = "{broken-registry-no-artifacts";
        Files.writeString(registry, sentinel);
        assertThrows(FactorDslRegistry.RegistryCorrupt.class, () -> r.get("missing", null));
        assertThrows(FactorDslRegistry.RegistryCorrupt.class, () -> r.list(null, null, 10));
        assertThrows(FactorDslRegistry.RegistryCorrupt.class, () -> r.gcPreview());
        assertEquals(sentinel, Files.readString(registry), "read paths must not rewrite corrupt index");
    }

    @Test
    void createVersionAddsDraftWithoutChangingOldVersion() {
        var r = reg();
        assertTrue(r.createDraft("my_factor", "v1", "", SRC, List.of(), "u").ok());
        assertTrue(r.markValidated("my_factor", 1, "v").ok());
        assertTrue(r.publish("my_factor", 1).ok());

        var created = r.createVersion("my_factor", "v2", "", "factor my_factor { value: open; }",
            List.of("next"), "u");
        assertTrue(created.ok(), created.message());
        assertEquals(2, created.artifact().version());
        assertEquals(DslStatus.DRAFT, created.artifact().status());
        assertEquals(DslStatus.PUBLISHED, r.get("my_factor", 1).status());
        assertFalse(r.createVersion("my_factor", "v3", "", SRC, List.of(), "u").ok(),
            "one active draft at a time");
        assertFalse(r.createDraft("my_factor", "again", "", SRC, List.of(), "u").ok(),
            "factor_create remains initial-only");
    }
}
