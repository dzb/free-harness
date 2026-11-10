package com.jujin.harness.market;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 审计 2026-09 新增工具方法：ID 白名单与 null 安全错误描述。 */
class DataUtilsSafetyTest {

    @Test
    void isSafeId_blocksTraversalAndOversized() {
        assertTrue(DataUtils.isSafeId("default"));
        assertTrue(DataUtils.isSafeId("web-8f3a2b1c"));
        assertTrue(DataUtils.isSafeId("600519.SH"));
        assertFalse(DataUtils.isSafeId("../../config"));
        assertFalse(DataUtils.isSafeId("a/b"));
        assertFalse(DataUtils.isSafeId("a\\b"));
        assertFalse(DataUtils.isSafeId(""));
        assertFalse(DataUtils.isSafeId(null));
        assertFalse(DataUtils.isSafeId("x".repeat(65)));
    }

    @Test
    void errorMessage_neverNull_forMapOf() {
        assertEquals("boom", DataUtils.errorMessage(new IllegalStateException("boom")));
        // NPE 的 getMessage() 为 null — Map.of("error", null) 正是二次崩溃源
        assertNotNull(DataUtils.errorMessage(new NullPointerException()));
        assertEquals("NullPointerException", DataUtils.errorMessage(new NullPointerException()));
    }
}
