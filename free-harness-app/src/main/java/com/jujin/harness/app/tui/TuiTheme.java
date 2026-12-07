package com.jujin.harness.app.tui;

import org.jline.utils.AttributedStyle;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * TUI 语义色板 — 支持主题切换；默认 OpenCode 暗色，另保留原 256 色主题。
 *
 * <p>终端支持 truecolor 时 OpenCode 使用 RGB，否则回退到 256 色索引；classic
 * 主题刻意只使用 256 色索引，保持旧终端的原始观感；{@code NO_COLOR} 时全部无颜色。
 * 不设置背景色，保留终端自身背景/透明度。
 */
final class TuiTheme {

    enum Role {
        TEXT, EMPHASIS, HEADING, MUTED, SUBTLE, PRIMARY, INFO, ACCENT,
        SUCCESS, WARNING, ERROR, CODE, BORDER, STRONG
    }

    /** 新主题在这里加枚举值和对应 palette 即可。 */
    enum Theme {
        OPENCODE("opencode", "OpenCode"),
        CLASSIC("classic", "Classic 256");

        final String id;
        final String label;
        Theme(String id, String label) { this.id = id; this.label = label; }
    }

    private record Color(int ansi, int r, int g, int b, boolean rgb) {
        static Color ansi(int index) { return new Color(index, 0, 0, 0, false); }
        static Color rgb(int ansi, int r, int g, int b) {
            return new Color(ansi, r, g, b, true);
        }
    }

    private static final Map<Role, Color> OPENCODE = Map.ofEntries(
        Map.entry(Role.TEXT,      Color.rgb(255, 0xe0, 0xe0, 0xe0)),
        Map.entry(Role.EMPHASIS,  Color.rgb(180, 0xe5, 0xc0, 0x7b)),
        Map.entry(Role.HEADING,   Color.rgb(180, 0xe5, 0xc0, 0x7b)),
        Map.entry(Role.MUTED,     Color.rgb(245, 0x6a, 0x6a, 0x6a)),
        Map.entry(Role.SUBTLE,    Color.rgb(238, 0x4b, 0x4c, 0x5c)),
        Map.entry(Role.PRIMARY,   Color.rgb(216, 0xfa, 0xb2, 0x83)),
        Map.entry(Role.INFO,      Color.rgb(75,  0x5c, 0x9c, 0xf5)),
        Map.entry(Role.ACCENT,    Color.rgb(141, 0x9d, 0x7c, 0xd8)),
        Map.entry(Role.SUCCESS,   Color.rgb(114, 0x7f, 0xd8, 0x8f)),
        Map.entry(Role.WARNING,   Color.rgb(215, 0xf5, 0xa7, 0x42)),
        Map.entry(Role.ERROR,     Color.rgb(204, 0xe0, 0x6c, 0x75)),
        Map.entry(Role.CODE,      Color.rgb(117, 0x56, 0xb6, 0xc2)),
        Map.entry(Role.BORDER,    Color.rgb(240, 0x4b, 0x4c, 0x5c)),
        Map.entry(Role.STRONG,    Color.rgb(255, 0xff, 0xff, 0xff))
    );

    /** 旧版 TUI 的 256 色观感，保留给 classic 主题。 */
    private static final Map<Role, Color> CLASSIC = Map.ofEntries(
        Map.entry(Role.TEXT,      Color.ansi(250)),
        Map.entry(Role.EMPHASIS,  Color.ansi(255)),
        Map.entry(Role.HEADING,   Color.ansi(110)),
        Map.entry(Role.MUTED,     Color.ansi(245)),
        Map.entry(Role.SUBTLE,    Color.ansi(238)),
        Map.entry(Role.PRIMARY,   Color.ansi(110)),
        Map.entry(Role.INFO,      Color.ansi(81)),
        Map.entry(Role.ACCENT,    Color.ansi(110)),
        Map.entry(Role.SUCCESS,   Color.ansi(114)),
        Map.entry(Role.WARNING,   Color.ansi(179)),
        Map.entry(Role.ERROR,     Color.ansi(174)),
        Map.entry(Role.CODE,      Color.ansi(117)),
        Map.entry(Role.BORDER,    Color.ansi(238)),
        Map.entry(Role.STRONG,    Color.ansi(255))
    );

    static final String RESET = "\u001b[0m";
    static final String DIM = "\u001b[2m";
    static final String BOLD = "\u001b[1m";

    private static final boolean NO_COLOR = System.getenv("NO_COLOR") != null;
    private static final boolean TRUE_COLOR = !NO_COLOR && detectTrueColor();
    private static Theme active = Theme.OPENCODE;

    static String GREEN;
    static String CYAN;
    static String YELLOW;
    static String RED;
    static String ACCENT;
    static String CODE;
    /** 正文普通文字。 */
    static String BODY;
    /** 加粗/强调。 */
    static String EMPHASIS;
    /** 标题（classic 下与加粗不同色）。 */
    static String HEADING;
    static String MUTED;
    static String BORDER;
    static String STRONG;

    static {
        refresh();
    }

    private TuiTheme() {}

    static List<Theme> themes() { return List.of(Theme.values()); }

    static String themeId() { return active.id; }

    static String themeLabel() { return active.label; }

    static boolean isTheme(String id) { return theme(id) != null; }

    static boolean setTheme(String id) {
        Theme next = theme(id);
        if (next == null) return false;
        active = next;
        refresh();
        return true;
    }

    private static Theme theme(String id) {
        if (id == null) return null;
        String normalized = id.strip().toLowerCase(Locale.ROOT);
        for (Theme t : Theme.values()) if (t.id.equals(normalized)) return t;
        return null;
    }

    private static void refresh() {
        GREEN = ansi(Role.SUCCESS);
        CYAN = ansi(Role.INFO);
        YELLOW = ansi(Role.WARNING);
        RED = ansi(Role.ERROR);
        // TuiMain 的 ACCENT 是提示符主色；工具名单独使用 Role.ACCENT。
        ACCENT = ansi(Role.PRIMARY);
        CODE = ansi(Role.CODE);
        BODY = ansi(Role.TEXT);
        EMPHASIS = ansi(Role.EMPHASIS);
        HEADING = ansi(Role.HEADING);
        MUTED = ansi(Role.MUTED);
        BORDER = ansi(Role.BORDER);
        STRONG = ansi(Role.STRONG);
    }

    private static Color color(Role role) {
        return (active == Theme.CLASSIC ? CLASSIC : OPENCODE).get(role);
    }

    private static boolean detectTrueColor() {
        String ct = System.getenv("COLORTERM");
        if (ct != null) {
            String v = ct.toLowerCase(Locale.ROOT);
            if (v.contains("truecolor") || v.contains("24bit")) return true;
        }
        String term = System.getenv("TERM");
        return term != null && term.toLowerCase(Locale.ROOT).contains("direct");
    }

    static AttributedStyle fg(Role role) {
        if (NO_COLOR) return AttributedStyle.DEFAULT;
        Color c = color(role);
        return TRUE_COLOR && c.rgb()
            ? AttributedStyle.DEFAULT.foregroundRgb((c.r() << 16) | (c.g() << 8) | c.b())
            : AttributedStyle.DEFAULT.foreground(c.ansi());
    }

    static AttributedStyle bold(Role role) {
        return fg(role).bold();
    }

    static String ansi(Role role) {
        if (NO_COLOR) return "";
        Color c = color(role);
        if (!TRUE_COLOR || !c.rgb()) return "\u001b[38;5;" + c.ansi() + "m";
        return "\u001b[38;2;" + c.r() + ";" + c.g() + ";" + c.b() + "m";
    }
}
