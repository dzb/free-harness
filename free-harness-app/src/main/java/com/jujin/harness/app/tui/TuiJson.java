package com.jujin.harness.app.tui;

import java.util.LinkedHashMap;
import java.util.Map;

import org.jline.utils.AttributedStringBuilder;

/** TUI 命令层共享的小工具（B5d）：JSON/字符串/数值/单位格式化。 */
final class TuiJson {

    private TuiJson() {}

    static int intOf(Object v) {
        if (v instanceof Number n) return Math.max(0, n.intValue());
        try { return v == null ? 0 : Math.max(0, Integer.parseInt(String.valueOf(v))); }
        catch (RuntimeException e) { return 0; }
    }

    static String fmtTokens(long n) {
        return n >= 1000 ? (n / 1000.0) >= 10 ? String.valueOf(n / 1000) + "k"
            : String.format("%.1fk", n / 1000.0) : String.valueOf(n);
    }

    static String pad(String s, int n) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < n) sb.append(' ');
        return sb.toString();
    }

    static String brief(String body) {
        if (body == null) return "";
        String b = body.replaceAll("\s+", " ").strip();
        return b.length() > 160 ? b.substring(0, 160) + "…" : b;
    }

    static String strMap(Map<?, ?> m, String k) {
        Object v = m != null ? m.get(k) : null;
        return v != null ? String.valueOf(v) : "";
    }

    static String metricLine(String label, String value, String suffix,
                                     TuiTheme.Role color, boolean bold) {
        var b = new AttributedStringBuilder();
        b.append("  " + label + " ", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(value, bold ? TuiTheme.bold(color) : TuiTheme.fg(color));
        if (suffix != null) b.append(" " + suffix, TuiTheme.fg(TuiTheme.Role.MUTED));
        return b.toAnsi();
    }

    static double dbl(Object v) {
        return v instanceof Number n ? n.doubleValue() : 0;
    }

    static String fmtYi(double v) {
        return String.format("%,.2f", v);
    }

    static String signedYi(double v) {
        return String.format("%+,.2f", v);
    }

    static String sparkline(java.util.List<Double> vals) {
        if (vals == null || vals.isEmpty()) return "";
        String chars = "▁▂▃▄▅▆▇█";
        double min = vals.stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double max = vals.stream().mapToDouble(Double::doubleValue).max().orElse(0);
        if (max - min < 1e-9) return String.valueOf(chars.charAt(3)).repeat(vals.size());
        var sb = new StringBuilder();
        for (double v : vals) {
            int idx = (int) Math.round((v - min) / (max - min) * (chars.length() - 1));
            sb.append(chars.charAt(Math.max(0, Math.min(chars.length() - 1, idx))));
        }
        return sb.toString();
    }

    static String padDisplay(String s, int width) {
        int w = TuiMarkdownRenderer.displayWidth(s);
        return w >= width ? s : s + " ".repeat(width - w);
    }

    static String percent(Object v) {
        if (!(v instanceof Number n)) return null;
        double d = n.doubleValue();
        double pct = d <= 1.0 ? d * 100 : d;
        return Math.round(pct) + "%";
    }

    static int num(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    static String str(Map<String, Object> m, String k) {
        Object v = m != null ? m.get(k) : null;
        return v != null ? String.valueOf(v) : "";
    }

    static final class Json {
        static Map<String, Object> parse(String raw) {
            try {
                var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(raw);
                return obj != null ? obj.toMap() : new java.util.LinkedHashMap<>();
            } catch (Exception e) { return new java.util.LinkedHashMap<>(); }
        }
        static String write(Object o) {
            return com.jujin.freeway.commons.json.JsonUtils.toJson(o);
        }
    }
}
