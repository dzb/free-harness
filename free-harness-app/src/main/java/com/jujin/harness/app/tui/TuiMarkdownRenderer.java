package com.jujin.harness.app.tui;

import org.jline.terminal.Terminal;

/**
 * 轻量 markdown 渲染（TUI ANSI 子集，B5b 从 TuiMain 外移的纯函数）。
 *
 * <p>只覆盖子集：标题/粗体/行内 code/列表/表格。delta 行缓冲、表格块缓冲与代码块状态
 * 仍是 TuiMain 的流式状态（B5c 再搬），这里全部是纯函数，输出/ANSI/换行逐字节不变。
 */
final class TuiMarkdownRenderer {

    private TuiMarkdownRenderer() {}

    /** 单行 markdown → ANSI（标题/粗体/行内 code）。基础色由调用方设置。 */
    static String md(String line) {
        String base = TuiTheme.BODY;
        // 标题（#/##/###）→ 加粗 + 青
        if (line.matches("^#{1,4}\\s+.*")) {
            String head = line.replaceFirst("^#+\\s*", "");
            head = inline(head);
            return TuiTheme.BOLD + TuiTheme.HEADING + head + TuiTheme.RESET + base;
        }
        return base + inline(line) + "\u001b[0m";
    }

    /** 行内渲染：`code` → 青；**bold** → 加粗。code 先抽取防 bold 误伤。 */
    static String inline(String s) {
        var codes = new java.util.ArrayList<String>();
        var m = java.util.regex.Pattern.compile("`([^`]+)`").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            codes.add(m.group(1));
            m.appendReplacement(sb, "\u0000" + (codes.size() - 1) + "\u0000");
        }
        m.appendTail(sb);
        s = sb.toString();
        // 粗体：**x** → 亮白加粗（重点更醒目），恢复后回正文色
        s = s.replaceAll("\\*\\*([^*]+)\\*\\*",
            TuiTheme.BOLD + TuiTheme.EMPHASIS + "$1" + "\u001b[22m" + TuiTheme.BODY);
        // 恢复 code span（蓝青）
        for (int i = 0; i < codes.size(); i++)
            s = s.replace("\u0000" + i + "\u0000",
                TuiTheme.CODE + codes.get(i) + "\u001b[22m" + TuiTheme.BODY);
        return s;
    }

    /**
     * 是否为表格行：{@code strip()} 后以 {@code |} 开头，且至少 2 个单元格——
     * {@code | 引用} 这类只有一对竖线的普通行不算（竖线数 ≥ 3 或非空单元格 ≥ 2）。
     */
    static boolean isTableRow(String line) {
        if (line == null) return false;
        String s = line.strip();
        if (!s.startsWith("|")) return false;
        long pipes = s.chars().filter(ch -> ch == '|').count();
        if (pipes >= 3) return true;
        return splitTableCells(line).stream().filter(c -> !c.isEmpty()).count() >= 2;
    }

    /** 按 {@code |} 切单元格（去掉首尾边框竖线），每格 strip。 */
    static java.util.List<String> splitTableCells(String line) {
        String s = line.strip();
        if (s.startsWith("|")) s = s.substring(1);
        if (s.endsWith("|")) s = s.substring(0, s.length() - 1);
        var cells = new java.util.ArrayList<String>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '|') {
                cells.add(s.substring(start, i).strip());
                start = i + 1;
            }
        }
        cells.add(s.substring(start).strip());
        return cells;
    }

    /** 分隔行：每个非空单元格都形如 {@code :?-{1,}:?}，且至少一个非空。 */
    static boolean isTableSeparator(java.util.List<String> cells) {
        boolean any = false;
        for (String c : cells) {
            if (c.isEmpty()) continue;
            if (!c.matches("^:?-{1,}:?$")) return false;
            any = true;
        }
        return any;
    }

    /**
     * 表格块 → 渲染后的行（含两空格缩进；分隔行只用于确定对齐方式，不输出）。
     * 无数据行（例如全是分隔行）→ 返回空列表。
     */
    static java.util.List<String> renderTable(java.util.List<String> lines) {
        return renderTable(lines, Integer.MAX_VALUE);
    }

    /**
     * 表格块 → 渲染后的行。{@code maxWidth} 为含两空格缩进的总宽上限（终端宽度-2）；
     * 超宽时按列收缩 + 单元格换行，不再让终端把整行硬折导致竖线错位。
     */
    static java.util.List<String> renderTable(java.util.List<String> lines, int maxWidth) {
        var rows = new java.util.ArrayList<java.util.List<String>>();
        char[] aligns = null;
        int ncols = 0;
        for (String line : lines) {
            var cells = splitTableCells(line);
            if (isTableSeparator(cells)) {
                if (aligns == null) {
                    aligns = new char[cells.size()];
                    for (int c = 0; c < cells.size(); c++) aligns[c] = alignOf(cells.get(c));
                }
                ncols = Math.max(ncols, cells.size());
                continue;
            }
            rows.add(cells);
            ncols = Math.max(ncols, cells.size());
        }
        if (rows.isEmpty() || ncols == 0) return java.util.List.of();

        char[] al = new char[ncols];
        for (int c = 0; c < ncols; c++)
            al[c] = aligns != null && c < aligns.length ? aligns[c] : 'l';

        int[] widths = new int[ncols];
        for (var cells : rows) {
            for (int c = 0; c < ncols; c++) {
                String raw = c < cells.size() ? cells.get(c) : "";
                widths[c] = Math.max(widths[c], displayWidth(raw));
            }
        }
        for (int c = 0; c < ncols; c++) widths[c] = Math.max(1, widths[c]);

        // 总宽 = 3（"  |"）+ Σ(列宽 + 3)；超限时从最宽列逐格收缩（最低 3 列宽）
        if (maxWidth != Integer.MAX_VALUE && maxWidth > 0) {
            int budget = maxWidth - 3 - 3 * ncols;
            int minCol = 3;
            if (budget >= ncols * minCol) {
                while (sumInts(widths) > budget) {
                    int idx = widestAbove(widths, minCol);
                    if (idx < 0) break;
                    widths[idx]--;
                }
            }
        }

        var rendered = new java.util.ArrayList<String>();
        for (int r = 0; r < rows.size(); r++) {
            var cells = rows.get(r);
            var wrapped = new java.util.ArrayList<java.util.List<String>>(ncols);
            int linesPerRow = 1;
            for (int c = 0; c < ncols; c++) {
                String raw = c < cells.size() ? cells.get(c) : "";
                var chunks = wrapStyledCell(raw, widths[c]);
                if (chunks.isEmpty()) chunks = java.util.List.of("");
                wrapped.add(chunks);
                linesPerRow = Math.max(linesPerRow, chunks.size());
            }
            for (int li = 0; li < linesPerRow; li++) {
                var styled = new java.util.ArrayList<String>(ncols);
                for (int c = 0; c < ncols; c++) {
                    var chunks = wrapped.get(c);
                    styled.add(li < chunks.size() ? chunks.get(li) : "");
                }
                String row = tableRowLine(styled, widths, al);
                // 表头加粗（内容本身仍走 inline 的配色），数据行保持安静
                rendered.add(r == 0 ? "\u001b[1m" + row : row);
            }
            if (r == 0 && aligns != null) rendered.add(tableSeparatorLine(widths));
        }
        return rendered;
    }

    private static int sumInts(int[] a) {
        int n = 0;
        for (int v : a) n += v;
        return n;
    }

    private static int widestAbove(int[] widths, int min) {
        int idx = -1;
        for (int i = 0; i < widths.length; i++) {
            if (widths[i] <= min) continue;
            if (idx < 0 || widths[i] > widths[idx]) idx = i;
        }
        return idx;
    }

    /**
     * 按显示宽度换行（CJK 2 列、ANSI 0 列）。优先在空格/中日韩字符/全角标点处断，
     * 超长英文单词按字符断，保证每段可见宽度 ≤ width。
     */
    static java.util.List<String> wrapDisplay(String text, int width) {
        return wrapDisplay(text, width, false);
    }

    /** keepClosing=true：不把收尾标点（，。）】等）甩到下一行开头。 */
    static java.util.List<String> wrapDisplay(String text, int width, boolean keepClosing) {
        var out = new java.util.ArrayList<String>();
        if (text == null || text.isEmpty()) { out.add(""); return out; }
        int w = Math.max(1, width);
        int start = 0;
        while (start < text.length()) {
            int cur = 0, i = start, lastBreak = -1;
            while (i < text.length()) {
                int cp = text.codePointAt(i);
                int cc = Character.charCount(cp);
                String ch = text.substring(i, i + cc);
                int cw = displayWidth(ch);
                if (cur + cw > w && i > start) break;
                cur += cw;
                if (cp == ' ' || cp == '\t' || breakable(cp)) lastBreak = i + cc;
                i += cc;
            }
            int cut = i >= text.length() ? text.length()
                : (lastBreak > start ? lastBreak : i);
            out.add(text.substring(start, cut).stripTrailing());
            start = cut;
            while (start < text.length() && text.charAt(start) == ' ') start++;
        }
        if (keepClosing) fixOrphanPunctuation(out);
        return out;
    }

    private static boolean isClosingPunct(int cp) {
        return "，。；：、！？）》】」』".indexOf(cp) >= 0;
    }

    /** 把行首的收尾标点回贴到上一行（最多超宽 2 列，换取可读性）。 */
    private static void fixOrphanPunctuation(java.util.List<String> lines) {
        for (int i = 1; i < lines.size(); i++) {
            while (!lines.get(i).isEmpty()) {
                int cp = lines.get(i).codePointAt(0);
                if (!isClosingPunct(cp)) break;
                int cc = Character.charCount(cp);
                lines.set(i - 1, lines.get(i - 1) + lines.get(i).substring(0, cc));
                lines.set(i, lines.get(i).substring(cc));
            }
        }
        lines.removeIf(String::isEmpty);
    }

    /** 可在其后换行的 CJK 字符/全角标点。 */
    private static boolean breakable(int cp) {
        return Character.isIdeographic(cp)
            || (cp >= 0x3040 && cp <= 0x30FF)
            || "，。；：、！？）》】」』".indexOf(cp) >= 0;
    }

    // ── 行内 Markdown 感知换行 ─────────────────────────────
    // 旧实现在原始文本上换行后再 inline()，粗体/代码跨行时标记会被切断（** 裸露）。
    // 这里先把 **粗体** / `code` 解析成带样式的最小单元，再按显示宽度换行并逐行重新上色。

    private static final int ST_PLAIN = 0;
    private static final int ST_BOLD = 1;
    private static final int ST_CODE = 2;

    private record Segment(String text, int style) {}

    private record Atom(String text, int style, int width, boolean breakAfter) {}

    /** 解析行内 {@code **bold**} 与 {@code `code`}；未闭合的标记按普通文本保留。 */
    private static java.util.List<Segment> parseSegments(String s) {
        var out = new java.util.ArrayList<Segment>();
        var plain = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            if (s.charAt(i) == '`') {
                int end = s.indexOf('`', i + 1);
                if (end > i + 1) {
                    if (plain.length() > 0) { out.add(new Segment(plain.toString(), ST_PLAIN)); plain.setLength(0); }
                    out.add(new Segment(s.substring(i + 1, end), ST_CODE));
                    i = end + 1;
                    continue;
                }
            }
            if (s.startsWith("**", i)) {
                int end = s.indexOf("**", i + 2);
                if (end > i + 2) {
                    if (plain.length() > 0) { out.add(new Segment(plain.toString(), ST_PLAIN)); plain.setLength(0); }
                    out.add(new Segment(s.substring(i + 2, end), ST_BOLD));
                    i = end + 2;
                    continue;
                }
            }
            plain.append(s.charAt(i));
            i++;
        }
        if (plain.length() > 0) out.add(new Segment(plain.toString(), ST_PLAIN));
        return out;
    }

    private static java.util.List<Atom> atoms(java.util.List<Segment> segments) {
        var out = new java.util.ArrayList<Atom>();
        for (var seg : segments) {
            for (int i = 0; i < seg.text().length(); ) {
                int cp = seg.text().codePointAt(i);
                int cc = Character.charCount(cp);
                String ch = seg.text().substring(i, i + cc);
                out.add(new Atom(ch, seg.style(), displayWidth(ch),
                    cp == ' ' || cp == '\t' || breakable(cp)));
                i += cc;
            }
        }
        return out;
    }

    private static java.util.List<java.util.List<Atom>> wrapAtoms(java.util.List<Atom> atoms, int width,
                                                                  boolean keepClosing) {
        if (atoms.isEmpty()) return java.util.List.of(java.util.List.of());
        var lines = new java.util.ArrayList<java.util.List<Atom>>();
        int start = 0;
        while (start < atoms.size()) {
            int w = 0, lastBreak = -1, i = start;
            while (i < atoms.size()) {
                Atom a = atoms.get(i);
                if (w + a.width() > width && i > start) break;
                w += a.width();
                if (a.breakAfter()) lastBreak = i + 1;
                i++;
            }
            int cut = i >= atoms.size() ? atoms.size() : (lastBreak > start ? lastBreak : i);
            var line = new java.util.ArrayList<Atom>(atoms.subList(start, cut));
            while (!line.isEmpty() && line.get(line.size() - 1).text().isBlank()) line.remove(line.size() - 1);
            lines.add(line);
            start = cut;
            while (start < atoms.size() && atoms.get(start).text().isBlank()) start++;
        }
        if (keepClosing) fixOrphanAtoms(lines);
        return lines;
    }

    private static void fixOrphanAtoms(java.util.List<java.util.List<Atom>> lines) {
        for (int i = 1; i < lines.size(); i++) {
            while (!lines.get(i).isEmpty()) {
                Atom first = lines.get(i).get(0);
                int cp = first.text().codePointAt(0);
                if (!isClosingPunct(cp)) break;
                lines.get(i - 1).add(first);
                lines.get(i).remove(0);
            }
        }
        lines.removeIf(java.util.List::isEmpty);
    }

    private static String styleCode(int style, boolean heading) {
        return switch (style) {
            case ST_BOLD -> TuiTheme.BOLD + TuiTheme.EMPHASIS;
            case ST_CODE -> TuiTheme.CODE;
            default -> heading ? TuiTheme.BOLD + TuiTheme.HEADING : TuiTheme.BODY;
        };
    }

    private static String renderAtoms(java.util.List<Atom> line, boolean heading) {
        var sb = new StringBuilder();
        int current = -1;
        for (Atom a : line) {
            if (a.style() != current) {
                sb.append(styleCode(a.style(), heading));
                current = a.style();
            }
            sb.append(a.text());
        }
        return sb.append("\u001b[0m").toString();
    }

    /** 行内样式感知的换行（正文/标题/列表），返回已上色、可直接打印的行。 */
    static java.util.List<String> wrapStyledMarkdown(String raw, int width, boolean heading) {
        if (raw == null || raw.isEmpty()) return java.util.List.of("");
        String text = heading ? raw.replaceFirst("^#+\\s*", "") : raw;
        String prefix = "";
        if (!heading) {
            var m = java.util.regex.Pattern
                .compile("^(\\s*(?:[-*+]|\\d+[.)])\\s+|\\s*>\\s?)").matcher(text);
            if (m.find()) {
                prefix = m.group(1);
                text = text.substring(prefix.length());
            }
        }
        int pw = displayWidth(prefix);
        int avail = Math.max(8, width - pw);
        var lines = wrapAtoms(atoms(parseSegments(text)), avail, true);
        var out = new java.util.ArrayList<String>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            String body = renderAtoms(lines.get(i), heading);
            out.add(i == 0 ? prefix + body : " ".repeat(pw) + body);
        }
        return out;
    }

    /** 表格单元格：不做列表/标题前缀识别，返回已上色、按宽度切好的片段。 */
    static java.util.List<String> wrapStyledCell(String raw, int width) {
        if (raw == null || raw.isEmpty()) return java.util.List.of("");
        // 普通单元格走无样式快路径：少一堆 ANSI，表格文本保持可 grep/可复制
        if (!raw.contains("**") && raw.indexOf('`') < 0) {
            return wrapDisplay(raw, width);
        }
        var lines = wrapAtoms(atoms(parseSegments(raw)), Math.max(1, width), false);
        var out = new java.util.ArrayList<String>(lines.size());
        for (var line : lines) out.add(renderAtoms(line, false));
        return out;
    }

    /**
     * 正文换行 + 列表悬挂缩进：{@code - item} 的续行对齐到内容起点，而不是回到行首。
     */
    static java.util.List<String> wrapProse(String line, int width) {
        if (line == null || line.isEmpty()) return java.util.List.of("");
        String prefix = "";
        var m = java.util.regex.Pattern
            .compile("^(\\s*(?:[-*+]|\\d+[.)])\\s+|\\s*>\\s?)").matcher(line);
        if (m.find()) prefix = m.group(1);
        String rest = line.substring(prefix.length());
        int pw = displayWidth(prefix);
        int avail = Math.max(8, width - pw);
        var chunks = wrapDisplay(rest, avail, true);
        var out = new java.util.ArrayList<String>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            out.add(i == 0 ? prefix + chunks.get(i) : " ".repeat(pw) + chunks.get(i));
        }
        return out;
    }

    /** 一行表格（ASCII 边框 + 按对齐方式补空格）。 */
    private static String tableRowLine(java.util.List<String> cells, int[] widths, char[] aligns) {
        var sb = new StringBuilder(TuiTheme.BODY + "  |");
        for (int c = 0; c < widths.length; c++) {
            String cell = c < cells.size() ? cells.get(c) : "";
            int pad = Math.max(0, widths[c] - displayWidth(cell));
            sb.append(' ');
            if (aligns[c] == 'r') {
                sb.append(" ".repeat(pad)).append(cell);
            } else if (aligns[c] == 'c') {
                int left = pad / 2;
                sb.append(" ".repeat(left)).append(cell).append(" ".repeat(pad - left));
            } else {
                sb.append(cell).append(" ".repeat(pad));
            }
            sb.append(" |");
        }
        return sb.append("\u001b[0m").toString();
    }

    /** 分隔线（ASCII 短横；与数据行同列宽，保证每根 | 位置一致）。 */
    private static String tableSeparatorLine(int[] widths) {
        var sb = new StringBuilder(TuiTheme.BORDER + "  |");
        for (int w : widths) sb.append("-".repeat(w + 2)).append('|');
        return sb.append("\u001b[0m").toString();
    }

    /** 分隔格里 `---` 左 / `---:` 右 / `:---:` 居中；空或非法 → 左。 */
    private static char alignOf(String cell) {
        String c = cell.strip();
        if (c.isEmpty()) return 'l';
        boolean left = c.startsWith(":");
        boolean right = c.endsWith(":");
        if (left && right) return 'c';
        return right ? 'r' : 'l';
    }

    /** 可见显示宽度：ANSI 转义不计列，CJK/全角算 2 列，零宽修饰符 0 列，其余 1 列。 */
    static int displayWidth(String s) {
        int w = 0;
        for (int i = 0; i < s.length(); ) {
            if (s.charAt(i) == '\u001b') {
                i = skipAnsi(s, i);
                continue;
            }
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (isZeroWidth(cp)) continue;
            w += isWide(cp) ? 2 : 1;
        }
        return w;
    }

    /** 终端列数（拿不到时按 80，避免除零/负宽）。 */
    static int terminalWidth(Terminal t) {
        try {
            int w = t != null ? t.getWidth() : 0;
            return w > 0 ? w : 80;
        } catch (Exception e) {
            return 80;
        }
    }

    /** 零宽修饰/连接字符：ZWJ、变体选择符、肤色修饰、组合附加符——终端不额外占列。 */
    private static boolean isZeroWidth(int cp) {
        return cp == 0x200B || cp == 0x200C || cp == 0x200D
            || (cp >= 0x0300 && cp <= 0x036F)
            || (cp >= 0xFE00 && cp <= 0xFE0F)
            || (cp >= 0x1F3FB && cp <= 0x1F3FF);
    }

    /** 跳过一个 CSI 序列（ESC [ … 终止字节 0x40–0x7E）；返回其后下标。 */
    private static int skipAnsi(String s, int escAt) {
        int i = escAt + 1;
        if (i < s.length() && s.charAt(i) == '[') {
            i++;
            while (i < s.length() && (s.charAt(i) < 0x40 || s.charAt(i) > 0x7E)) i++;
            return i < s.length() ? i + 1 : i;
        }
        return i;
    }

    /** East Asian Wide/Fullwidth 区段（CJK 汉字、假名、谚文、全角标点/字母、emoji）。 */
    private static boolean isWide(int cp) {
        return (cp >= 0x1100 && cp <= 0x115F)
            || (cp >= 0x2E80 && cp <= 0xA4CF && cp != 0x303F)
            || (cp >= 0xA960 && cp <= 0xA97F)
            || (cp >= 0xAC00 && cp <= 0xD7A3)
            || (cp >= 0xF900 && cp <= 0xFAFF)
            || (cp >= 0xFE10 && cp <= 0xFE19)
            || (cp >= 0xFE30 && cp <= 0xFE6F)
            || (cp >= 0xFF00 && cp <= 0xFF60)
            || (cp >= 0xFFE0 && cp <= 0xFFE6)
            || (cp >= 0x1F300 && cp <= 0x1FAFF && !(cp >= 0x1F3FB && cp <= 0x1F3FF))
            || (cp >= 0x20000 && cp <= 0x3FFFD);
    }
}
