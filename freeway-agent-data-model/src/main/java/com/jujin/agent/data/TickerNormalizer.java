package com.jujin.agent.data;

import java.util.Locale;

/**
 * Normalizes stock codes to canonical form across A-share, US, and HK markets.
 *
 * <pre>
 *   A-share:  600519, SH600519, 688017.SH → 600519
 *   US:       AAPL, aapl → AAPL
 *   HK:       00700, 0700.HK, HK00700 → 00700
 * </pre>
 */
public final class TickerNormalizer {

    private TickerNormalizer() {}

    /** Normalize any ticker to canonical form. Returns empty string for invalid input. */
    public static String normalize(String input) {
        if (input == null || input.isBlank()) return "";
        String s = input.trim().toUpperCase(Locale.ROOT);
        Market market = Market.detect(s);
        return switch (market) {
            case US -> normalizeUs(s);
            case HK -> normalizeHk(s);
            case CN -> normalizeCn(s);
        };
    }

    /** Normalize with explicit market hint. */
    public static String normalize(String input, Market market) {
        if (input == null || input.isBlank()) return "";
        String s = input.trim().toUpperCase(Locale.ROOT);
        return switch (market) {
            case US -> normalizeUs(s);
            case HK -> normalizeHk(s);
            case CN -> normalizeCn(s);
        };
    }

    // ── US: strip dots, keep letters ──────────────────────────
    private static String normalizeUs(String s) {
        int dot = s.indexOf('.');
        if (dot > 0) s = s.substring(0, dot);
        // Remove any non-alphabetic chars (just in case)
        s = s.replaceAll("[^A-Z]", "");
        return s.length() >= 1 && s.length() <= 5 ? s : "";
    }

    // ── HK: ensure 5-digit zero-padded code ───────────────────
    private static String normalizeHk(String s) {
        // Strip .HK suffix
        if (s.endsWith(".HK")) s = s.substring(0, s.length() - 3);
        // Strip HK prefix
        if (s.startsWith("HK") && s.length() > 2) s = s.substring(2);
        // Strip non-digits
        s = s.replaceAll("\\D", "");
        // Zero-pad to 5 digits
        if (s.length() >= 1 && s.length() <= 5) {
            return String.format("%05d", Integer.parseInt(s));
        }
        return "";
    }

    // ── CN: existing logic ────────────────────────────────────
    private static String normalizeCn(String s) {
        int dot = s.indexOf('.');
        if (dot > 0) s = s.substring(0, dot);
        if (s.length() > 6 && (s.startsWith("SH") || s.startsWith("SZ") || s.startsWith("BJ"))) {
            s = s.substring(2);
        }
        return s.length() == 6 ? s : "";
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

    /** Returns "sh" for Shanghai, "sz" for Shenzhen, "bj" for Beijing. */
    public static String marketPrefix(String code) {
        if (hasExchangeSuffix(code))
            return code.substring(code.length() - 2).toLowerCase(Locale.ROOT);
        if (code.startsWith("6") || code.startsWith("9")) return "sh";
        if (code.startsWith("8")) return "bj";
        return "sz";
    }

    /** Qualified CN code for Tencent (e.g. "sh600519"). */
    public static String qualified(String code) {
        String base = stripSuffix(code);
        return marketPrefix(code) + base;
    }

    /** TickFlow symbol format: 600519.SH, AAPL.US, 00700.HK.
     *  If code already has exchange suffix, returns it as-is. */
    public static String toTickFlow(String code, Market market) {
        if (hasExchangeSuffix(code)) return code;
        return switch (market) {
            case CN -> code + "." + marketPrefix(code).toUpperCase(Locale.ROOT);
            case US -> code + ".US";
            case HK -> code + ".HK";
        };
    }

    /** Yahoo Finance symbol for a given market. */
    public static String toYahoo(String code, Market market) {
        return switch (market) {
            case US -> code;
            case HK -> code.replaceFirst("^0+", "") + ".HK";
            case CN -> qualified(code);
        };
    }

}
