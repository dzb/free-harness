package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** TUI markdown 渲染器 — 粗体/标题/code span/普通行（轮次 7 用户反馈：** 裸露难看）。 */
class TuiMarkdownTest {

    @Test
    void boldRendersWithSgr1AndRestoresBase() {
        String out = TuiMarkdownRenderer.md("现价 **6.30 元**，破净状态");
        assertTrue(out.contains(TuiTheme.BOLD + TuiTheme.EMPHASIS + "6.30 元" + "\u001b[22m"), out);
        assertFalse(out.contains("**"), "粗体标记必须消除: " + out);
        assertTrue(out.contains(TuiTheme.BODY), "基础正文色保留");
    }

    @Test
    void headingRendersBoldCyanWithoutHash() {
        String out = TuiMarkdownRenderer.md("### 估值证据");
        assertTrue(out.contains("估值证据"), out);
        assertFalse(out.contains("###"), out);
        assertTrue(out.contains(TuiTheme.BOLD + TuiTheme.HEADING), "标题用主题标题色");
    }

    @Test
    void codeSpanRendersCyanAndIsProtectedFromBold() {
        String out = TuiMarkdownRenderer.md("调用 `get_valuation_history` 与 **结论**");
        assertTrue(out.contains(TuiTheme.CODE + "get_valuation_history" + "\u001b[22m"), out);
        assertTrue(out.contains(TuiTheme.BOLD + TuiTheme.EMPHASIS + "结论" + "\u001b[22m"), out);
        assertFalse(out.contains("`"), out);
    }

    @Test
    void plainLineUnchangedExceptBase() {
        String out = TuiMarkdownRenderer.md("- 列表项保持原样");
        assertTrue(out.startsWith(TuiTheme.BODY + "- 列表项"), out);
        assertTrue(out.endsWith("\u001b[0m"), "行尾 reset 防颜色泄漏: " + out);
    }

    @Test
    void chineseBoldAdjacentToCjkWorks() {
        // 中文词边界：**结论** 前后无空格也必须渲染（常见 markdown 解析坑）
        String out = TuiMarkdownRenderer.md("这是**重点结论**请看");
        assertTrue(out.contains(TuiTheme.BOLD + TuiTheme.EMPHASIS + "重点结论" + "\u001b[22m"), out);
        assertFalse(out.contains("**"), out);
    }

    private static String strip(String s) {
        return s.replaceAll("\u001b\\[[0-9;]*m", "");
    }

    @Test
    void boldAcrossSoftWrapKeepsStyleAndHidesMarkers() {
        String raw = "**如果你在这个方向有仓位，这是减仓信号，而不是加仓信号。 **";
        var lines = TuiMarkdownRenderer.wrapStyledMarkdown(raw, 20, false);
        assertTrue(lines.size() > 1, "应换行: " + lines);
        for (String line : lines) {
            assertFalse(strip(line).contains("**"), "标记不得裸露: " + line);
            assertTrue(line.contains(TuiTheme.BOLD), "每段都重新上粗体: " + line);
            assertTrue(TuiMarkdownRenderer.displayWidth(strip(line)) <= 20, line);
        }
        assertTrue(String.join("", lines.stream().map(TuiMarkdownTest::strip).toList())
            .contains("减仓信号"));
    }

    @Test
    void closingPunctuationDoesNotOrphanOnNextLine() {
        var plain = TuiMarkdownRenderer.wrapDisplay("北向 · 成交口径（沪股通+深股通）", 15, true);
        for (int i = 1; i < plain.size(); i++) {
            if (plain.get(i).isEmpty()) continue;
            assertFalse("，。；：、！？）》】」』".indexOf(plain.get(i).charAt(0)) >= 0,
                "行首不得是收尾标点: " + plain);
        }
        var styled = TuiMarkdownRenderer.wrapStyledMarkdown(
            "出；此处只有成交额（活跃度），不能据此判断资金方向。", 12, false);
        for (int i = 1; i < styled.size(); i++) {
            String visible = strip(styled.get(i));
            assertFalse(visible.isEmpty()
                || "，。；：、！？）》】」』".indexOf(visible.charAt(0)) >= 0,
                "样式行首不得是收尾标点: " + styled);
        }
    }

    @Test
    void codeSpanAcrossSoftWrapKeepsCodeColor() {
        var lines = TuiMarkdownRenderer.wrapStyledMarkdown(
            "调用 `get_valuation_history_with_a_very_long_name` 查看历史", 16, false);
        for (String line : lines) {
            assertFalse(strip(line).contains("`"), "反引号不得裸露: " + line);
        }
        assertTrue(lines.stream().anyMatch(l -> l.contains(TuiTheme.CODE)
                || TuiTheme.CODE.isEmpty()), "代码片段应有代码色: " + lines);
        assertTrue(String.join("", lines.stream().map(TuiMarkdownTest::strip).toList())
            .contains("get_valuation_history_with_a_very_long_name"));
    }
}
