package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** TUI markdown 表格块渲染 — 列宽按显示宽度（CJK=2 列）、分隔行只定对齐、ASCII 边框。 */
class TuiTableTest {

    /** 去掉 ANSI SGR，只看终端上真正占列的字符。 */
    private static String strip(String s) {
        return s.replaceAll("\u001b\\[[0-9;]*m", "");
    }

    /** 每个 {@code |} 所在的**显示列**（CJK 占 2 列，不能用 char 下标）。 */
    private static List<Integer> pipeColumns(String stripped) {
        var cols = new ArrayList<Integer>();
        int w = 0;
        for (int i = 0; i < stripped.length(); ) {
            int cp = stripped.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '|') cols.add(w);
            else w += TuiMarkdownRenderer.displayWidth(new String(Character.toChars(cp)));
        }
        return cols;
    }

    /** 用户截图里那张 4 列表。 */
    private static final List<String> SHOT = List.of(
        "| 代码 | 名称 | 现价 | 涨跌幅 |",
        "|---|----|---:|----:|",
        "| 600519 | 贵州茅台 | 1457.10 | +1.01% |",
        "| 601318 | 中国平安 | 38.84 | +1.28% |");

    @Test
    void screenshotTableRendersAlignedAndEatsSeparatorLine() {
        var out = TuiMarkdownRenderer.renderTable(SHOT).stream().map(TuiTableTest::strip).toList();

        assertEquals(4, out.size(), "3 行数据 + 1 行 ASCII 分隔线（原 |---| 分隔行被吃掉）");
        assertEquals(List.of(
            "  | 代码   | 名称     |    现价 | 涨跌幅 |",
            "  |--------|----------|---------|--------|",
            "  | 600519 | 贵州茅台 | 1457.10 | +1.01% |",
            "  | 601318 | 中国平安 |   38.84 | +1.28% |"), out);

        var expected = pipeColumns(out.get(0));
        for (var line : out) {
            assertEquals(expected, pipeColumns(line), "每行 | 的显示列必须一致: " + line);
        }
        assertFalse(out.get(1).contains("---:"), "对齐标记不出现在输出里");
    }

    @Test
    void adaptiveWidthWrapsCellsAndKeepsPipesAligned() {
        var lines = List.of(
            "| 代码 | 名称 | 说明 |",
            "|---|---|---|",
            "| 600519 | 贵州茅台 | 白酒龙头，长期关注渠道库存与批价变化，以及分红政策 |");
        var rendered = TuiMarkdownRenderer.renderTable(lines, 40);

        for (String line : rendered) {
            assertTrue(TuiMarkdownRenderer.displayWidth(strip(line)) <= 40,
                "每行不得超过终端宽度: " + TuiMarkdownRenderer.displayWidth(strip(line)) + " " + strip(line));
        }
        var stripped = rendered.stream().map(TuiTableTest::strip).toList();
        var expected = pipeColumns(stripped.get(0));
        for (String line : stripped) {
            assertEquals(expected, pipeColumns(line), "换行后竖线仍需对齐: " + line);
        }
        String joined = String.join("", stripped);
        assertTrue(joined.contains("白酒龙头"), "内容保留: " + joined);
        assertTrue(joined.contains("分红政策"), "长单元格内容不得被截断: " + joined);
    }

    @Test
    void wrapDisplayRespectsCjkWidthAndBreaksLongWords() {
        var chunks = TuiMarkdownRenderer.wrapDisplay("白酒龙头长期关注渠道库存与批价变化", 10);
        for (String c : chunks) assertTrue(TuiMarkdownRenderer.displayWidth(c) <= 10, c);
        assertEquals("白酒龙头长期关注渠道库存与批价变化", String.join("", chunks));

        var word = TuiMarkdownRenderer.wrapDisplay("abcdefghijklmnopqrstuvwxyz", 8);
        for (String c : word) assertTrue(TuiMarkdownRenderer.displayWidth(c) <= 8, c);
        assertEquals("abcdefghijklmnopqrstuvwxyz", String.join("", word));
    }

    @Test
    void boldInsideWrappedCellDoesNotLeakMarkers() {
        var lines = List.of(
            "| 名称 | 说明 |",
            "|---|---|",
            "| **贵州茅台** | **白酒龙头长期关注渠道库存与批价变化以及分红政策** |");
        var out = TuiMarkdownRenderer.renderTable(lines, 34).stream().map(TuiTableTest::strip).toList();
        String joined = String.join("", out);
        assertFalse(joined.contains("**"), "粗体标记不得裸露: " + joined);
        assertTrue(joined.contains("白酒龙头"), joined);
        assertTrue(joined.contains("分红政策"), joined);
    }

    @Test
    void wrapProseKeepsListHangingIndent() {
        var parts = TuiMarkdownRenderer.wrapProse("- 白酒龙头长期关注渠道库存与批价变化以及分红政策", 16);
        assertTrue(parts.size() > 1, "应换行: " + parts);
        assertTrue(parts.get(0).startsWith("- "), parts.get(0));
        for (int i = 1; i < parts.size(); i++) {
            assertTrue(parts.get(i).startsWith("  "), "续行悬挂缩进: " + parts.get(i));
            assertFalse(parts.get(i).startsWith("  - "), "续行不带列表标记");
        }
    }

    @Test
    void cjkCellAndAsciiCellShareColumnWidth() {
        // 同一列里 600519（6 列）与 贵州茅台（8 列）：补空格数不同，总宽相同
        var lines = List.of(
            "| 名称 |",
            "|------|",
            "| 600519 |",
            "| 贵州茅台 |");
        var out = TuiMarkdownRenderer.renderTable(lines).stream().map(TuiTableTest::strip).toList();

        assertEquals("  | 名称     |", out.get(0));
        assertEquals("  | 600519   |", out.get(2), "6 列内容补 2 空格到 8 列");
        assertEquals("  | 贵州茅台 |", out.get(3), "8 列内容不补");
        assertEquals(TuiMarkdownRenderer.displayWidth(out.get(2)), TuiMarkdownRenderer.displayWidth(out.get(3)),
            "两行显示宽度相同");
        assertEquals(pipeColumns(out.get(2)), pipeColumns(out.get(3)));
        assertNotEquals(out.get(2).length(), out.get(3).length(), "char 长度不同（CJK 占 2 列）");
    }

    @Test
    void rightAlignedColumnPadsOnTheLeft() {
        var lines = List.of(
            "| 名称 | 涨幅 |",
            "|---|---:|",
            "| A | +1% |");
        var out = TuiMarkdownRenderer.renderTable(lines).stream().map(TuiTableTest::strip).toList();

        assertEquals("  | 名称 | 涨幅 |", out.get(0));
        assertEquals("  |------|------|", out.get(1));
        assertEquals("  | A    |  +1% |", out.get(2), "右对齐：+1% 靠右补左空格");
        assertEquals(pipeColumns(out.get(0)), pipeColumns(out.get(2)));
    }

    @Test
    void boldInsideCellStillRenders() {
        var lines = List.of(
            "| 名称 | 状态 |",
            "|---|---|",
            "| **贵州茅台** | 正常 |");
        var rendered = TuiMarkdownRenderer.renderTable(lines);

        assertTrue(rendered.get(2).contains(TuiTheme.BOLD + TuiTheme.EMPHASIS + "贵州茅台"),
            "格子里 **粗体** 仍渲染: " + rendered.get(2));
        assertFalse(rendered.get(2).contains("**"), "粗体标记不得裸露");
        assertFalse(strip(rendered.get(2)).contains("**"), "粗体标记必须消除");
        // 宽度按可见文本算（4 汉字 = 8 列），不是按带 ** 的原文
        var header = strip(rendered.get(0));
        var row = strip(rendered.get(2));
        assertEquals(TuiMarkdownRenderer.displayWidth(header), TuiMarkdownRenderer.displayWidth(row), "表头与数据行等宽");
        assertEquals(pipeColumns(header), pipeColumns(row));
    }

    @Test
    void nonTableLinesAreNotCaptured() {
        assertFalse(TuiMarkdownRenderer.isTableRow("- 列表项"));
        assertFalse(TuiMarkdownRenderer.isTableRow("| 引用一句"), "单对竖线不算表格");
        assertFalse(TuiMarkdownRenderer.isTableRow(""));
        assertTrue(TuiMarkdownRenderer.isTableRow("| A | B |"));
        assertTrue(TuiMarkdownRenderer.isTableRow("  | A | B |"), "允许前导空格");
        assertTrue(TuiMarkdownRenderer.isTableRow("| A | B"), "尾竖线可省略");
        // 非表格行渲染路径不变
        assertEquals(TuiTheme.BODY + "- 列表项保持原样\u001b[0m", TuiMarkdownRenderer.md("- 列表项保持原样"));
    }

    @Test
    void singleCellRowRejectedButRenderableDirectly() {
        // 单行单列不满足 isTableRow（会被当普通行），直接交给 renderTable 也不能崩
        assertFalse(TuiMarkdownRenderer.isTableRow("| 引用 |"));
        var single = TuiMarkdownRenderer.renderTable(List.of("| A |", "|---|", "| B |")).stream()
            .map(TuiTableTest::strip).toList();
        assertEquals(List.of("  | A |", "  |---|", "  | B |"), single, "单列表格可渲染");
    }

    @Test
    void degenerateTablesDoNotThrow() {
        assertTrue(TuiMarkdownRenderer.renderTable(List.of()).isEmpty());
        assertTrue(TuiMarkdownRenderer.renderTable(List.of("|---|---|")).isEmpty(), "全是分隔行：不崩、不输出");

        // 没有分隔行 → 全部左对齐
        var noSep = TuiMarkdownRenderer.renderTable(List.of("| A |   | 7 |")).stream()
            .map(TuiTableTest::strip).toList();
        assertEquals(List.of("  | A |   | 7 |"), noSep);

        // 空单元格：补齐后仍对齐
        var emptyCells = TuiMarkdownRenderer.renderTable(List.of("| A |  | C |", "|---|---|---|", "| 1 | 2 | |"))
            .stream().map(TuiTableTest::strip).toList();
        assertEquals(3, emptyCells.size());
        assertEquals(pipeColumns(emptyCells.get(0)), pipeColumns(emptyCells.get(2)));
    }

    @Test
    void streamingBuffersWholeTableBlockUntilNextPlainLine() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        // 直接构造 DumbTerminal：走 TerminalBuilder 时 JLine 可能挑到 PosixPtyTerminal
        // （输出写进 pty 而不是我们给的 ByteArrayOutputStream，用例随机拿到空字符串；
        //   实测捕获到 system-err 的 "Stream Closed at PosixPtyTerminal.pumpOut"）
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        String text;
        try {
            var tui = new TuiMain("http://localhost");

            tui.emitMarkdownLine(term, "| 代码 | 名称 |");
            tui.emitMarkdownLine(term, "|---|---|");
            tui.emitMarkdownLine(term, "| 600519 | 贵州茅台 |");
            assertEquals(0, out.size(), "表格行先入缓冲，不得逐行直接打印");

            tui.emitMarkdownLine(term, "- 列表项");
        } finally {
            term.close();   // close 才把 writer 里剩下的字节全部刷出
        }
        text = out.toString(java.nio.charset.StandardCharsets.UTF_8);

        assertTrue(text.contains("  | 600519 | 贵州茅台 |"), "表格整块已输出: " + text);
        assertTrue(text.indexOf("| 代码") < text.indexOf("- 列表项"), "表格先于后续普通行输出");
        assertFalse(text.contains("|---|"), "分隔行不输出");
        assertTrue(text.contains("- 列表项"), "普通行照常追加");
    }

    @Test
    void streamingTailFlushesTrailingTable() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        // 直接构造 DumbTerminal：走 TerminalBuilder 时 JLine 可能挑到 PosixPtyTerminal
        // （输出写进 pty 而不是我们给的 ByteArrayOutputStream，用例随机拿到空字符串；
        //   实测捕获到 system-err 的 "Stream Closed at PosixPtyTerminal.pumpOut"）
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        try {
            var tui = new TuiMain("http://localhost");
            tui.emitMarkdownLine(term, "| A | B |");
            tui.emitMarkdownLine(term, "|---|---|");
            tui.emitMarkdownLine(term, "| 1 | 2 |");
            tui.flushTableBlock(term);   // 流结束时的收尾
        } finally {
            term.close();
        }
        String text = out.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(text.contains("  | 1 | 2 |"), "流结束时表格块必须 flush: " + text);
    }

    @Test
    void separatorOnlyBlockIsEchoedNotDropped() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        // 直接构造 DumbTerminal：走 TerminalBuilder 时 JLine 可能挑到 PosixPtyTerminal
        // （输出写进 pty 而不是我们给的 ByteArrayOutputStream，用例随机拿到空字符串；
        //   实测捕获到 system-err 的 "Stream Closed at PosixPtyTerminal.pumpOut"）
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        try {
            var tui = new TuiMain("http://localhost");
            tui.emitMarkdownLine(term, "|---|---|");   // 孤立分隔行（无表头/无数据）
            tui.flushTableBlock(term);
        } finally {
            term.close();
        }
        String text = out.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(text.contains("|---|---|"), "退化块原样输出，不静默吞掉: " + text);
    }

    @Test
    void displayWidthCountsCjkAsTwoAndIgnoresAnsi() {
        assertEquals(6, TuiMarkdownRenderer.displayWidth("600519"));
        assertEquals(8, TuiMarkdownRenderer.displayWidth("贵州茅台"));
        assertEquals(5, TuiMarkdownRenderer.displayWidth("+1.01"));
        assertEquals(8, TuiMarkdownRenderer.displayWidth("\u001b[1m贵州茅台\u001b[22m"), "ANSI 不占列");
        assertEquals(0, TuiMarkdownRenderer.displayWidth("\u001b[0m"));
        assertEquals(2, TuiMarkdownRenderer.displayWidth("👍🏽"), "肤色修饰符不额外占列");
    }
}
