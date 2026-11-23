package com.jujin.harness.kernel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * API key 清洗 — 终端 bracketed paste 残留与控制字符（2026-11-21 实机 401 事故的回归钉）。
 */
class ApiKeySanitizerTest {

    private static final String ESC = "\u001b";

    @Test
    void stripsBracketedPasteWrappers() {
        String raw = ESC + "[200~sk-abc123" + ESC + "[201~";
        assertEquals("sk-abc123", ApiKeySanitizer.sanitize(raw),
            "首尾完整括起粘贴（两个 ESC 都在）");
    }

    @Test
    void stripsOrphanMarkersWhenEscIsLost() {
        // 实机 config.json 的形态：开头 ESC 在、结尾 ESC 丢了，残留 [201~
        assertEquals("sk-abc123", ApiKeySanitizer.sanitize(ESC + "[200~sk-abc123[201~"));
        assertEquals("sk-abc123", ApiKeySanitizer.sanitize("sk-abc123[201~"));
        assertEquals("sk-abc123", ApiKeySanitizer.sanitize("[200~sk-abc123"));
    }

    @Test
    void stripsNewlinesSpacesAndTabs() {
        assertEquals("sk-abc", ApiKeySanitizer.sanitize("sk-abc\n"));
        assertEquals("sk-abc", ApiKeySanitizer.sanitize("  sk-abc  "));
        assertEquals("sk-abc", ApiKeySanitizer.sanitize("\tsk-abc\t"));
        // 空格分隔的多 token（粘贴带说明文字）→ 取第一个
        assertEquals("sk-abc", ApiKeySanitizer.sanitize("sk-abc  sk-def"));
    }

    @Test
    void leavesCleanKeysUntouched() {
        assertEquals("sk-abc123", ApiKeySanitizer.sanitize("sk-abc123"));
        assertEquals("", ApiKeySanitizer.sanitize(null));
        assertEquals("", ApiKeySanitizer.sanitize(""));
        assertEquals("", ApiKeySanitizer.sanitize("   \n\t "));
        assertFalse(ApiKeySanitizer.changed("sk-abc123", ApiKeySanitizer.sanitize("sk-abc123")));
    }

    @Test
    void isIdempotent() {
        String[] samples = {
            ESC + "[200~sk-abc123" + ESC + "[201~",
            "sk-abc123[201~",
            "  sk-abc \n",
            "sk-abc  sk-def",
            "sk-abc123",
            "",
        };
        for (String s : samples) {
            String once = ApiKeySanitizer.sanitize(s);
            assertEquals(once, ApiKeySanitizer.sanitize(once), "幂等: [" + s.replace(ESC, "<ESC>") + "]");
        }
    }

    @Test
    void warningReportsLengthsOnlyNeverContent() {
        String raw = ESC + "[200~sk-secret999" + ESC + "[201~";
        String clean = ApiKeySanitizer.sanitize(raw);
        String msg = ApiKeySanitizer.warning("SEARCH_API_KEY", raw, clean);
        assertTrue(msg.contains("原长 " + raw.length() + " → 清理后 " + clean.length()), msg);
        assertFalse(msg.contains("sk-secret999"), "告警文案绝不能带 key 内容: " + msg);
    }

    @Test
    void changedDetectsDirtyInput() {
        assertTrue(ApiKeySanitizer.changed("sk-abc\n", "sk-abc"));
        assertFalse(ApiKeySanitizer.changed(null, ""), "null 与空串等价");
        assertFalse(ApiKeySanitizer.changed("sk-abc", "sk-abc"));
    }
}
