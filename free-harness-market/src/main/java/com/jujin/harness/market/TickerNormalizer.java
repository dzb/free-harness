package com.jujin.harness.market;

import java.util.Locale;

/**
 * Normalizes A-share stock codes to canonical form.
 *
 * <pre>
 *   600519, SH600519, 688017.SH → 600519
 *   920000, BJ920000             → 920000
 * </pre>
 *
 * <p>港股/美股已随多市场支持一并移除（2026-10-31）：非 6 位数字代码归一为空串
 * （无效代码），不再猜测别的市场。
 */
public final class TickerNormalizer {

    private TickerNormalizer() {}

    /** Normalize any ticker to canonical form. Returns empty string for invalid input. */
    public static String normalize(String input) {
        return normalize(input, Market.CN);
    }

    /** Normalize with explicit market hint — 只有 A 股一种市场，参数保留以免调用面散开。 */
    public static String normalize(String input, Market market) {
        if (input == null || input.isBlank()) return "";
        return normalizeCn(input.trim().toUpperCase(Locale.ROOT));
    }

    private static String normalizeCn(String s) {
        int dot = s.indexOf('.');
        if (dot > 0) s = s.substring(0, dot);
        if (s.length() > 6 && (s.startsWith("SH") || s.startsWith("SZ") || s.startsWith("BJ"))) {
            s = s.substring(2);
        }
        // 2026-11-07：旧实现只查长度——任意 6 字符中文串（如"诊断一下茅台"）都会
        // 被当成代码放行。A 股代码 = 6 位数字，此处分明。
        return s.matches("[0-9]{6}") ? s : "";
    }

    // ── Market prefix for external APIs ───────────────────────

    /** Check if code already has an exchange suffix like .SH / .SZ / .BJ. */
    public static boolean hasExchangeSuffix(String code) {
        return code != null && (code.endsWith(".SH") || code.endsWith(".SZ") || code.endsWith(".BJ"));
    }

    /** Strip exchange suffix: "000906.SH" → "000906". */
    public static String stripSuffix(String code) {
        if (!hasExchangeSuffix(code)) return code;
        return code.substring(0, code.length() - 3);
    }

    /** Returns "sh" for Shanghai, "sz" for Shenzhen, "bj" for Beijing.
     *  CN 段表：6/9(900 B)→sh；0/2/3→sz；8/4/920→bj（审计 5.1：旧实现 920→sh、43→sz）。 */
    public static String marketPrefix(String code) {
        if (hasExchangeSuffix(code))
            return code.substring(code.length() - 2).toLowerCase(Locale.ROOT);
        if (code == null || code.isEmpty()) return "sz";
        if (code.startsWith("920") || code.startsWith("8") || code.startsWith("4")) return "bj";
        char first = code.charAt(0);
        return (first == '6' || first == '9') ? "sh" : "sz";
    }

    /**
     * 东财 market 号：{@code 1}=上海, {@code 0}=深圳/北交所。
     * 东财对北交所也用 0（与新浪 bj 前缀不同）——此处按东财口径。
     */
    public static String eastMoneyMarket(String code) {
        String p = marketPrefix(code);
        return "sh".equals(p) ? "1" : "0";
    }

    /** 东财 secid 形式（{@code 1.600519}）——push2/clist 系列接口的通用参数。 */
    public static String eastMoneySecid(String code) {
        return eastMoneyMarket(code) + "." + stripSuffix(code);
    }

    /** 东财 F10 用的交易所前缀（{@code SH}/{@code SZ}，北交所走 SZ——F10 无 BJ）。 */
    public static String eastMoneyF10Prefix(String code) {
        return "sh".equals(marketPrefix(code)) ? "SH" : "SZ";
    }

    /** Qualified CN code for Tencent (e.g. "sh600519"). */
    public static String qualified(String code) {
        String base = stripSuffix(code);
        return marketPrefix(code) + base;
    }

    /** TickFlow symbol format: 600519.SH. If code already has an exchange suffix, returns it as-is. */
    public static String toTickFlow(String code, Market market) {
        if (hasExchangeSuffix(code)) return code;
        return code + "." + marketPrefix(code).toUpperCase(Locale.ROOT);
    }
}
