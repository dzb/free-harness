package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** TUI markdown 渲染器 — 粗体/标题/code span/普通行（轮次 7 用户反馈：** 裸露难看）。 */
class TuiMarkdownTest {

    @Test
    void boldRendersWithSgr1AndRestoresBase() {
        String out = TuiMain.md("现价 **6.30 元**，破净状态");
        assertTrue(out.contains("\u001b[1m6.30 元\u001b[22m"), out);
        assertFalse(out.contains("**"), "粗体标记必须消除: " + out);
        assertTrue(out.contains("\u001b[38;5;250m"), "基础色 250 保留");
    }

    @Test
    void headingRendersBoldCyanWithoutHash() {
        String out = TuiMain.md("### 估值证据");
        assertTrue(out.contains("估值证据"), out);
        assertFalse(out.contains("###"), out);
        assertTrue(out.contains("\u001b[38;5;81m"), "标题用青色");
    }

    @Test
    void codeSpanRendersCyanAndIsProtectedFromBold() {
        String out = TuiMain.md("调用 `get_valuation_history` 与 **结论**");
        assertTrue(out.contains("\u001b[38;5;81mget_valuation_history\u001b[22m"), out);
        assertTrue(out.contains("\u001b[1m结论\u001b[22m"), out);
        assertFalse(out.contains("`"), out);
    }

    @Test
    void plainLineUnchangedExceptBase() {
        String out = TuiMain.md("- 列表项保持原样");
        assertTrue(out.startsWith("\u001b[38;5;250m- 列表项"), out);
        assertTrue(out.endsWith("\u001b[0m"), "行尾 reset 防颜色泄漏: " + out);
    }

    @Test
    void chineseBoldAdjacentToCjkWorks() {
        // 中文词边界：**结论** 前后无空格也必须渲染（常见 markdown 解析坑）
        String out = TuiMain.md("这是**重点结论**请看");
        assertTrue(out.contains("\u001b[1m重点结论\u001b[22m"), out);
        assertFalse(out.contains("**"), out);
    }
}
