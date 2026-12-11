package com.jujin.harness.app.tui;

import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

/** 终端输出纯工具（B5c-1 从 TuiMain 外移）：OUT_LOCK + 常用输出/布局方法。 */
final class TuiTerminal {

    private TuiTerminal() {}

    static void header(Terminal t, String title) {
        int cols = TuiMarkdownRenderer.terminalWidth(t);
        // 窄终端：标题本身先按显示宽度换行，避免标题+分隔线硬折行
        if (TuiMarkdownRenderer.displayWidth(title) > Math.max(12, cols - 8)) {
            for (String part : TuiMarkdownRenderer.wrapProse(title, Math.max(8, cols - 4))) {
                println(t, new AttributedStringBuilder()
                    .append("  " + part, TuiTheme.bold(TuiTheme.Role.PRIMARY)).toAnsi());
            }
            println(t, new AttributedStringBuilder()
                .append("  " + "─".repeat(Math.max(4, cols - 4)),
                    TuiTheme.fg(TuiTheme.Role.SUBTLE)).toAnsi());
            return;
        }
        println(t, "");
        var b = new AttributedStringBuilder();
        b.append("  " + title, TuiTheme.bold(TuiTheme.Role.PRIMARY));
        int lineWidth = Math.max(4, Math.min(50, cols - 4) - TuiMarkdownRenderer.displayWidth(title));
        b.append("  " + "─".repeat(lineWidth), TuiTheme.fg(TuiTheme.Role.SUBTLE));
        t.writer().println(b.toAnsi());
    }

    static void row(Terminal t, String label, String count, int total) {
        int n = 0;
        try { n = Integer.parseInt(count.strip()); } catch (Exception ignored) { }
        double pct = total > 0 ? n * 100.0 / total : 0;
        var b = new AttributedStringBuilder();
        b.append("  ").append(pct >= 95 ? "✓" : pct >= 60 ? "◐" : "✗",
            TuiTheme.fg(pct >= 95 ? TuiTheme.Role.SUCCESS : pct >= 60 ? TuiTheme.Role.WARNING : TuiTheme.Role.ERROR));
        b.append(" ").append(label, TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append("  " + n + "/" + total + " (" + String.format("%.1f", pct) + "%)",
            TuiTheme.fg(pct >= 95 ? TuiTheme.Role.MUTED : TuiTheme.Role.WARNING));
        t.writer().println(b.toAnsi());
    }

    static void metric(Terminal t, String label, String value) {
        var b = new AttributedStringBuilder();
        b.append("  " + label + ": ", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(value, TuiTheme.bold(TuiTheme.Role.STRONG));
        t.writer().println(b.toAnsi());
    }

    /**
     * 终端写入互斥锁：等待指示器的 ticker 线程与主线程（流式正文/工具行）都会写终端，
     * 不加锁会出现"一行被竖着劈开两半"。所有输出都走这把锁。
     */
    static final Object OUT_LOCK = new Object();

    static void println(Terminal t, String s) {
        synchronized (OUT_LOCK) { t.writer().println(s); t.flush(); }
    }

    static void print(Terminal t, String s) {
        synchronized (OUT_LOCK) { t.writer().print(s); t.flush(); }
    }

    static void dim(Terminal t, String s) { println(t, TuiMain.DIM + s + TuiMain.R); }
    static void hint(Terminal t, String s) { println(t, TuiMain.YELLOW + "  " + s + TuiMain.R); }

    static void section(Terminal t, String title, String rawJson) {
        header(t, title);
        println(t, TuiMain.DIM + "  " + rawJson.replace(",", ",\n  ").replace("{", "")
            .replace("}", "").replace("[", "").replace("]", "").strip() + TuiMain.R);
    }


    /** 长分割线：正文/工具块与相邻内容之间的视觉边界。 */
    static void divider(Terminal terminal) {
        int width = Math.max(20, TuiMarkdownRenderer.terminalWidth(terminal) - 4);
        println(terminal, TuiTheme.BORDER + "  " + "─".repeat(width) + TuiMain.R);
    }


    static void err(Terminal t, String msg) {
        t.writer().println(new AttributedStringBuilder()
            .append("  ✗ " + msg, TuiTheme.fg(TuiTheme.Role.ERROR)).toAnsi());
    }
}
