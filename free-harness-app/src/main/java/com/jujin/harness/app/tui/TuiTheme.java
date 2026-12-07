package com.jujin.harness.app.tui;

import org.jline.utils.AttributedStyle;

/**
 * TUI 语义色板 — 默认参考 OpenCode 暗色语义色，终端支持 truecolor 时用 RGB，
 * 否则回退到 256 色索引；NO_COLOR 时全部退化为无颜色。
 *
 * <p>不设置背景色：保留终端自身背景/透明度，浅色终端仍由用户主题决定。
 */
final class TuiTheme {

    enum Role {
        TEXT(255, 0xe0, 0xe0, 0xe0),
        EMPHASIS(180, 0xe5, 0xc0, 0x7b),
        MUTED(245, 0x6a, 0x6a, 0x6a),
        SUBTLE(238, 0x4b, 0x4c, 0x5c),
        PRIMARY(216, 0xfa, 0xb2, 0x83),
        INFO(75, 0x5c, 0x9c, 0xf5),
        ACCENT(141, 0x9d, 0x7c, 0xd8),
        SUCCESS(114, 0x7f, 0xd8, 0x8f),
        WARNING(215, 0xf5, 0xa7, 0x42),
        ERROR(204, 0xe0, 0x6c, 0x75),
        CODE(117, 0x56, 0xb6, 0xc2),
        BORDER(240, 0x4b, 0x4c, 0x5c),
        STRONG(255, 0xff, 0xff, 0xff);

        final int ansi;
        final int r, g, b;
        Role(int ansi, int r, int g, int b) { this.ansi = ansi; this.r = r; this.g = g; this.b = b; }
    }

    static final String RESET = "\u001b[0m";
    static final String DIM = "\u001b[2m";
    static final String BOLD = "\u001b[1m";

    private static final boolean NO_COLOR = System.getenv("NO_COLOR") != null;
    private static final boolean TRUE_COLOR = !NO_COLOR && detectTrueColor();

    static final String GREEN = ansi(Role.SUCCESS);
    static final String CYAN = ansi(Role.INFO);
    static final String YELLOW = ansi(Role.WARNING);
    static final String RED = ansi(Role.ERROR);
    static final String ACCENT = ansi(Role.PRIMARY);
    static final String CODE = ansi(Role.CODE);
    /** 正文普通文字：OpenCode text（白灰）。 */
    static final String BODY = ansi(Role.TEXT);
    /** 加粗/标题：OpenCode emphasized yellow。 */
    static final String EMPHASIS = ansi(Role.EMPHASIS);
    static final String MUTED = ansi(Role.MUTED);
    static final String BORDER = ansi(Role.BORDER);
    static final String STRONG = ansi(Role.STRONG);

    private TuiTheme() {}

    private static boolean detectTrueColor() {
        String ct = System.getenv("COLORTERM");
        if (ct != null) {
            String v = ct.toLowerCase();
            if (v.contains("truecolor") || v.contains("24bit")) return true;
        }
        String term = System.getenv("TERM");
        return term != null && term.toLowerCase().contains("direct");
    }

    static AttributedStyle fg(Role role) {
        if (NO_COLOR) return AttributedStyle.DEFAULT;
        return TRUE_COLOR
            ? AttributedStyle.DEFAULT.foregroundRgb((role.r << 16) | (role.g << 8) | role.b)
            : AttributedStyle.DEFAULT.foreground(role.ansi);
    }

    static AttributedStyle bold(Role role) {
        return fg(role).bold();
    }

    static String ansi(Role role) {
        if (NO_COLOR) return "";
        return TRUE_COLOR
            ? "\u001b[38;2;" + role.r + ";" + role.g + ";" + role.b + "m"
            : "\u001b[38;5;" + role.ansi + "m";
    }
}
