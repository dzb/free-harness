package com.jujin.harness.agent.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 截断单源两语义（轮次 2）：truncate 原样 / clip 折叠空白。
 * 6 个模块的消费方语义靠此类单源，回归会传染。
 */
class TextsTest {

    @Test
    void truncateKeepsNewlines() {
        assertEquals("a\nb", Texts.truncate("a\nb", 10));
    }

    @Test
    void clipCollapsesWhitespace() {
        assertEquals("a b", Texts.clip("a \n b", 10));
    }

    @Test
    void exactLengthNoEllipsis() {
        String s = "abcde";
        assertEquals(s, Texts.truncate(s, 5));
        assertEquals(s, Texts.clip(s, 5));
    }

    @Test
    void overLengthAppendsEllipsis() {
        String t = Texts.truncate("abcdef", 5);
        assertTrue(t.startsWith("abcde") && t.endsWith("…"));
        String c = Texts.clip("ab cdef", 5);
        assertTrue(c.startsWith("ab cd") && c.endsWith("…"));
    }

    @Test
    void nullIsEmpty() {
        assertEquals("", Texts.truncate(null, 5));
        assertEquals("", Texts.clip(null, 5));
    }
}
