package com.jujin.harness.agent.tool;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 参数 glob：只有 * / ? 是通配，其余按字面量、区分大小写。 */
class PermissionGlobTest {

    @Test
    void starAndQuestionWildcards() {
        assertTrue(PermissionGlob.matches("https://*.evil.example/*", "https://a.evil.example/x"));
        assertTrue(PermissionGlob.matches("git *", "git push"));
        assertTrue(PermissionGlob.matches("a?c", "abc"));
        assertFalse(PermissionGlob.matches("a?c", "ac"));
        assertFalse(PermissionGlob.matches("a*c", "abcd"));
    }

    @Test
    void exactMatchAndCaseSensitivity() {
        assertTrue(PermissionGlob.matches("600519", "600519"));
        assertFalse(PermissionGlob.matches("600519", "60051"));
        assertFalse(PermissionGlob.matches("ABC", "abc"), "默认区分大小写");
    }

    @Test
    void regexMetacharactersAreLiteral() {
        assertTrue(PermissionGlob.matches("a.b", "a.b"));
        assertFalse(PermissionGlob.matches("a.b", "axb"));
        assertTrue(PermissionGlob.matches("a+b(c)", "a+b(c)"));
        assertTrue(PermissionGlob.matches("a[b]", "a[b]"));
        assertTrue(PermissionGlob.matches("a$^|", "a$^|"));
    }

    @Test
    void invalidPatternRejected() {
        assertThrows(IllegalArgumentException.class, () -> PermissionGlob.compile(""));
        assertThrows(IllegalArgumentException.class, () -> PermissionGlob.compile("   "));
        assertFalse(PermissionGlob.matches("a*", null));
    }
}
