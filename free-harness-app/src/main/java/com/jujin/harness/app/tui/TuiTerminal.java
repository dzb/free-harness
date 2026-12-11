package com.jujin.harness.app.tui;

import java.util.List;
import java.util.Map;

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

    static int barWidth(Terminal terminal, int prefixLen) {
        int cols;
        try { cols = terminal != null ? terminal.getWidth() : 80; } catch (Exception e) { cols = 80; }
        if (cols <= 0) cols = 80;
        return Math.max(BAR_MIN, Math.min(BAR_MAX, cols - prefixLen - 24));
    }
    static String hbar(int percent, int width) {
        int p = Math.max(0, Math.min(100, percent));
        int w = Math.max(BAR_MIN, Math.min(BAR_MAX, width));
        int filled = Math.round(p * w / 100f);
        return "[" + "█".repeat(filled) + "░".repeat(w - filled) + "] " + p + "%";
    }
    static void drawLine(Terminal terminal, String line) {
        terminal.writer().print("\r\u001b[2K" + line);
        terminal.flush();
    }
    static void clearLine(Terminal terminal) {
        terminal.writer().print("\r\u001b[2K");
        terminal.flush();
    }
    static String statusLine(Map<String, Object> status, int width, String prefix) {
        int pct = overallPercent(status);
        int ready = 0;
        int active = 0;
        Object wl = status != null ? status.get("watchlist") : null;
        if (wl instanceof List<?> rows) {
            for (Object o : rows) {
                if (o instanceof Map<?, ?> w && !Boolean.TRUE.equals(w.get("skipped"))) {
                    active++;
                    if (Boolean.TRUE.equals(w.get("klineReady"))
                        && Boolean.TRUE.equals(w.get("fundamentalsReady"))) ready++;
                }
            }
        }
        String line = prefix + "采集进度 " + hbar(pct, width) + " · 已就绪 " + ready + "/" + active + " 只";
        String reason = blockingReason(status);
        if (tier(status) == 2) line += " · 待配置: " + reason;
        return line;
    }

    static final int BAR_MIN = 20;
    static final int BAR_MAX = 48;

    static int overallPercent(Map<String, Object> status) {
        int done = 0;
        int total = 0;
        Object phasesObj = status != null ? status.get("phases") : null;
        if (phasesObj instanceof Map<?, ?> bp && bp.get("phases") instanceof Map<?, ?> phases) {
            for (Object v : phases.values()) {
                if (v instanceof Map<?, ?> p) {
                    int t = TuiJson.num(p.get("total"));
                    if (t > 0) {
                        done += TuiJson.num(p.get("completed"));
                        total += t;
                    }
                }
            }
        }
        return total > 0 ? Math.min(100, done * 100 / total) : 0;
    }
    static int tier(Map<String, Object> status) {
        if (Boolean.TRUE.equals(status != null ? status.get("ready") : null)) return 0;
        return llmConfigured(status) && anyKlineReady(status) ? 1 : 2;
    }
    static String blockingReason(Map<String, Object> status) {
        if (!llmConfigured(status)) return "LLM 未配置";
        if (!anyKlineReady(status)) return "自选无可用数据";
        if (!Boolean.TRUE.equals(status != null ? status.get("benchmarkReady") : null)) return "基准指数缺失";
        return "数据准备中";
    }

    static boolean anyKlineReady(Map<String, Object> status) {
        Object wl = status != null ? status.get("watchlist") : null;
        if (!(wl instanceof List<?> rows)) return false;
        for (Object o : rows) {
            if (o instanceof Map<?, ?> w && !Boolean.TRUE.equals(w.get("skipped"))
                && Boolean.TRUE.equals(w.get("klineReady"))) return true;
        }
        return false;
    }
    static boolean llmConfigured(Map<String, Object> status) {
        Object llm = status != null ? status.get("llm") : null;
        return llm instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("configured"));
    }

    static String formatSetupProgress(Map<String, Object> status) {
        int done = 0;
        int total = 0;
        Object phasesObj = status.get("phases");
        if (phasesObj instanceof Map<?, ?> bp && bp.get("phases") instanceof Map<?, ?> phases) {
            for (Object v : phases.values()) {
                if (v instanceof Map<?, ?> p) {
                    int t = TuiJson.num(p.get("total"));
                    if (t > 0) {
                        done += TuiJson.num(p.get("completed"));
                        total += t;
                    }
                }
            }
        }
        int pct = total > 0 ? Math.min(100, done * 100 / total) : 0;

        int ready = 0;
        int active = 0;
        Object wl = status.get("watchlist");
        if (wl instanceof List<?> rows) {
            for (Object o : rows) {
                if (o instanceof Map<?, ?> w && !Boolean.TRUE.equals(w.get("skipped"))) {
                    active++;
                    if (Boolean.TRUE.equals(w.get("klineReady"))
                        && Boolean.TRUE.equals(w.get("fundamentalsReady"))) ready++;
                }
            }
        }
        String stage = status.get("stage") != null
            ? String.valueOf(status.get("stage")) : "pending";
        return "进度 " + pct + "% · 已就绪 " + ready + "/" + active + " · 阶段 " + stage;
    }
}
