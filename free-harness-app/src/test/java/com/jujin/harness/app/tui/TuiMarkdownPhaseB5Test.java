package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B5b 补充契约（现有 Markdown/Table 测试之外的边界）：
 * 标题/列表软换行、未闭合标记、宽度极值（emoji/ZWJ/VS16）、省略号收尾、
 * 表格居中/ragged/header-only、Renderer 纯度与 TuiMain 流式分组。
 */
class TuiMarkdownPhaseB5Test {

    private static String strip(String s) {
        return s.replaceAll("\u001b\\[[0-9;]*m", "");
    }

    /** NO_COLOR 环境下主题常量为空：颜色断言只在有色模式下生效，结构断言始终生效。 */
    private static boolean colorEnabled() {
        return !TuiTheme.BODY.isEmpty() || !TuiTheme.HEADING.isEmpty();
    }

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

    @Test
    void headingLevelsAndInlineStyles() {
        for (String prefix : List.of("#", "##", "####")) {
            String out = TuiMarkdownRenderer.md(prefix + " 估值证据 **重点** `get_quote`");
            assertFalse(strip(out).contains("#"), out);
            assertFalse(strip(out).contains("**"), out);
            assertFalse(strip(out).contains("`"), out);
            if (colorEnabled()) {
                assertTrue(out.contains(TuiTheme.BOLD + TuiTheme.HEADING), out);
                assertTrue(out.contains(TuiTheme.BOLD + TuiTheme.EMPHASIS + "重点"), out);
                assertTrue(out.contains(TuiTheme.CODE + "get_quote"), out);
            }
        }

        String five = TuiMarkdownRenderer.md("##### 五级");
        assertEquals(TuiTheme.BODY + "##### 五级\u001b[0m", five,
            "5 级标题不在子集内，按普通行原样保留");
    }

    @Test
    void unclosedAndEmptyMarkersStayLiteral() {
        assertEquals(TuiTheme.BODY + "**open\u001b[0m",
            TuiMarkdownRenderer.md("**open"), "未闭合粗体不得误渲染");
        assertEquals(TuiTheme.BODY + "****\u001b[0m",
            TuiMarkdownRenderer.md("****"), "空粗体按字面量保留");
        assertTrue(TuiMarkdownRenderer.md("`code").contains("`"),
            "未闭合 code 按字面量保留");
    }

    @Test
    void headingAcrossSoftWrapKeepsStyleWithoutMarkers() {
        var lines = TuiMarkdownRenderer.wrapStyledMarkdown(
            "## 关于**白酒龙头**的渠道库存与批价变化", 12, true);

        assertTrue(lines.size() > 1, lines.toString());
        for (String line : lines) {
            String visible = strip(line);
            assertFalse(visible.contains("#"), line);
            assertFalse(visible.contains("**"), line);
            assertTrue(TuiMarkdownRenderer.displayWidth(visible) <= 12, line);
            if (colorEnabled()) {
                assertTrue(line.contains(TuiTheme.HEADING)
                    || line.contains(TuiTheme.EMPHASIS), "每段都要重新上标题/重点色: " + line);
            }
        }
        assertTrue(String.join("", lines.stream().map(TuiMarkdownPhaseB5Test::strip).toList())
            .contains("白酒龙头"));
    }

    @Test
    void listBoldAcrossSoftWrapKeepsIndentAndStyle() {
        var lines = TuiMarkdownRenderer.wrapStyledMarkdown(
            "- **白酒龙头长期关注渠道库存与批价变化**", 14, false);

        assertTrue(lines.size() > 1, lines.toString());
        assertTrue(strip(lines.get(0)).startsWith("- "), lines.toString());
        for (int i = 1; i < lines.size(); i++) {
            assertTrue(strip(lines.get(i)).startsWith("  "), "续行悬挂缩进: " + lines.get(i));
            assertFalse(strip(lines.get(i)).startsWith("  - "), "续行不带列表标记");
        }
        for (String line : lines) {
            assertFalse(strip(line).contains("**"), line);
            if (colorEnabled()) {
                assertTrue(line.contains(TuiTheme.BOLD), "每段都重新上粗体: " + line);
            }
        }
    }

    @Test
    void closingPunctuationIsPulledBackButEllipsisIsNot() {
        var pulled = TuiMarkdownRenderer.wrapDisplay("出；此处只有成交额（活跃度）", 12, true);
        for (int i = 1; i < pulled.size(); i++) {
            assertFalse(pulled.get(i).isEmpty(), pulled.toString());
            assertFalse("，。；：、！？）》】」』".indexOf(pulled.get(i).charAt(0)) >= 0,
                "收尾标点不得成为行首: " + pulled);
        }

        var ellipsis = TuiMarkdownRenderer.wrapDisplay("一二三四五六七八九十…", 20, true);
        assertEquals(2, ellipsis.size(), ellipsis.toString());
        assertEquals("…", ellipsis.get(1),
            "… 不在 keepClosing 集合——现状会孤立到下一行，钉住（已知限制）");
    }

    @Test
    void displayWidthHandlesAnsiCjkEmojiAndModifiers() {
        assertEquals(2, TuiMarkdownRenderer.displayWidth("\u001b[31m红\u001b[0m"),
            "ANSI 不计列");
        assertEquals(2, TuiMarkdownRenderer.displayWidth("红"));
        assertEquals(2, TuiMarkdownRenderer.displayWidth("😀"));
        assertEquals(2, TuiMarkdownRenderer.displayWidth("👍🏽"), "肤色修饰 0 列");
        assertEquals(1, TuiMarkdownRenderer.displayWidth("é"), "组合符 0 列");
        assertEquals(1, TuiMarkdownRenderer.displayWidth("❤"), "非 wide 基本字符 1 列");
        assertEquals(1, TuiMarkdownRenderer.displayWidth("❤️"), "VS16 0 列");
        assertEquals(6, TuiMarkdownRenderer.displayWidth("👨‍👩‍👧"),
            "ZWJ 家族按逐码点宽度累计（现状 6 列），钉住");
    }

    @Test
    void narrowWrapKeepsAllCharactersWithoutHang() {
        var lines = TuiMarkdownRenderer.wrapDisplay("白酒", 1);
        assertEquals("白酒", String.join("", lines), "极窄宽度不得丢字");
        assertTrue(lines.size() >= 2, lines.toString());

        var empty = TuiMarkdownRenderer.wrapDisplay("", 10);
        assertEquals(List.of(""), empty);

        var one = TuiMarkdownRenderer.wrapDisplay("abcdef", 0);
        assertEquals("abcdef", String.join("", one), "width<=0 按 max(1) 处理且不丢字");
    }

    @Test
    void tableCenterAlignmentAndPipeColumns() {
        var lines = List.of(
            "| 名称 | 涨幅 |",
            "|:---:|---|",
            "| A | +1% |");
        var out = TuiMarkdownRenderer.renderTable(lines).stream()
            .map(TuiMarkdownPhaseB5Test::strip).toList();

        assertEquals(3, out.size(), out.toString());
        var expected = pipeColumns(out.get(0));
        for (String line : out) assertEquals(expected, pipeColumns(line), line);
        assertFalse(out.get(1).contains(":"), "对齐标记不得输出");

        String cell = out.get(2).split("\\|")[1];
        int lead = cell.indexOf('A');
        int trail = cell.length() - 1 - lead;
        assertTrue(lead > 0 && Math.abs(lead - trail) <= 1,
            "居中列：左右空格基本相等 lead=" + lead + " trail=" + trail + " cell=[" + cell + "]");
    }

    @Test
    void tableRaggedRowsAndHeaderOnly() {
        var ragged = TuiMarkdownRenderer.renderTable(List.of(
            "| A | B |",
            "|---|---|",
            "| 1 |",
            "| 2 | 3 | 4 |")).stream()
            .map(TuiMarkdownPhaseB5Test::strip).toList();
        assertEquals(4, ragged.size(), "表头 + 分隔线 + 两数据行: " + ragged);
        var expected = pipeColumns(ragged.get(0));
        for (String line : ragged) assertEquals(expected, pipeColumns(line), line);
        assertTrue(String.join("", ragged).contains("4"), "多出的列不得丢内容");

        var headerOnly = TuiMarkdownRenderer.renderTable(List.of("| A | B |", "|---|---|"))
            .stream().map(TuiMarkdownPhaseB5Test::strip).toList();
        assertEquals(2, headerOnly.size(), "只有表头+分隔行 → 表头 + ASCII 分隔线");
        assertTrue(headerOnly.get(1).contains("---"));
    }

    @Test
    void tableOverwideWrapKeepsPipesAlignedAndContent() {
        var lines = List.of(
            "| 代码 | 名称 | 说明 |",
            "|---|---|---|",
            "| 600519 | 贵州茅台 | 白酒龙头，长期关注渠道库存与批价变化，以及分红政策 |");
        var out = TuiMarkdownRenderer.renderTable(lines, 36).stream()
            .map(TuiMarkdownPhaseB5Test::strip).toList();

        for (String line : out) {
            assertTrue(TuiMarkdownRenderer.displayWidth(line) <= 36,
                "超宽换行后每行不得超预算: " + line);
        }
        var expected = pipeColumns(out.get(0));
        for (String line : out) assertEquals(expected, pipeColumns(line), line);
        String joined = String.join("", out);
        assertTrue(joined.contains("白酒龙头"));
        assertTrue(joined.contains("分红政策"), "长内容不得截断");
    }

    @Test
    void tablePipeInsideCodeIsASplitCellToday() {
        // 已知限制：splitTableCells 不识别转义/代码内竖线，会拆列。钉住现状，不假装支持。
        var out = TuiMarkdownRenderer.renderTable(List.of(
            "| A | `x|y` |",
            "|---|---|",
            "| 1 | 2 |"));
        assertFalse(out.isEmpty());
        assertTrue(String.join("", out).contains("x"));
        assertTrue(String.join("", out).contains("y"));
    }

    @Test
    void rendererIsPureAndCoreMethodsTakeNoTerminal() {
        for (String name : List.of("md", "inline", "renderTable", "wrapDisplay",
            "wrapStyledMarkdown", "wrapProse", "displayWidth", "wrapStyledCell")) {
            for (var m : TuiMarkdownRenderer.class.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                for (Class<?> type : m.getParameterTypes()) {
                    assertNotSame(org.jline.terminal.Terminal.class, type,
                        name + " 不应依赖 Terminal");
                }
            }
        }
        for (var field : TuiMarkdownRenderer.class.getDeclaredFields()) {
            assertNotSame(org.jline.terminal.Terminal.class, field.getType(),
                "renderer 不应持有 Terminal 状态: " + field.getName());
        }
        assertEquals(TuiMarkdownRenderer.md("**a**"), TuiMarkdownRenderer.md("**a**"),
            "纯函数：同输入同输出");
    }

    @Test
    void tuiMainStreamingStillGroupsThroughRenderer() throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        var term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
            new java.io.ByteArrayInputStream(new byte[0]), out,
            java.nio.charset.StandardCharsets.UTF_8);
        try {
            var tui = new TuiMain("http://localhost");
            tui.emitMarkdownLine(term, "## 标题**重点**");
            tui.emitMarkdownLine(term, "| 代码 | 名称 |");
            tui.emitMarkdownLine(term, "|---|---|");
            tui.emitMarkdownLine(term, "| 600519 | 贵州茅台 |");
            tui.emitMarkdownLine(term, "- 收尾普通行");
            tui.flushTableBlock(term);
        } finally {
            term.close();
        }
        String text = out.toString(java.nio.charset.StandardCharsets.UTF_8);
        if (colorEnabled()) {
            assertTrue(text.contains(TuiTheme.HEADING) || text.contains(TuiTheme.EMPHASIS),
                "标题仍经 renderer 上色: " + text);
        }
        assertFalse(strip(text).contains("##"), text);
        assertTrue(text.contains("  | 600519 | 贵州茅台 |"), "表格块仍整块渲染: " + text);
        assertFalse(text.contains("|---|"), "分隔行不输出");
        assertTrue(text.indexOf("| 600519") < text.indexOf("- 收尾普通行"),
            "表格先于后续普通行输出");
    }
}
