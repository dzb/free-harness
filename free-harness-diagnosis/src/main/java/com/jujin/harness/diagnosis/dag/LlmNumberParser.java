package com.jujin.harness.diagnosis.dag;

/**
 * LLM 数值字段的宽容解析（审计 4.2 / G3）。
 *
 * <p>模型把数字写成 "75%"、"85.5"、"约13.5元"、"高" 都是常态。严格 {@code parseInt}
 * 抛异常会让整条管线作废（或降级为静默默认值）——两头都是坏结局。统一在此：
 * 抽取首个数字 → 舍入 → 钳制到合法域；无数值才回默认。
 */
public final class LlmNumberParser {

    private LlmNumberParser() {}

    private static final java.util.regex.Pattern NUM =
        java.util.regex.Pattern.compile("-?\\d+(\\.\\d+)?");

    /** 抽取首个数字为 int（四舍五入），钳制到 [min,max]；无数值 → def。 */
    public static int parseInt(Object raw, int def, int min, int max) {
        Double v = parseDouble(raw);
        if (v == null) return def;
        return clamp((int) Math.round(v), min, max);
    }

    /** 抽取首个数字为 double；无数值 → null。 */
    public static Double parseDouble(Object raw) {
        if (raw == null) return null;
        var m = NUM.matcher(raw.toString());
        if (!m.find()) return null;
        try {
            return Double.parseDouble(m.group());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final java.util.regex.Pattern UNSIGNED =
        java.util.regex.Pattern.compile("\\d+(\\.\\d+)?");

    /** 从区间字符串抽取全部非负数字（"12.50-13.00" → [12.5, 13.0] — 负号是区间分隔不是数值）。 */
    public static java.util.List<Double> numbersIn(String raw) {
        if (raw == null || raw.isBlank()) return java.util.List.of();
        var out = new java.util.ArrayList<Double>();
        var m = UNSIGNED.matcher(raw);
        while (m.find()) {
            try { out.add(Double.parseDouble(m.group())); }
            catch (NumberFormatException ignored) { }
        }
        return out;
    }

    public static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
