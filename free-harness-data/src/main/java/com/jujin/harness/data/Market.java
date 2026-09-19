package com.jujin.harness.data;

import java.util.Locale;

/** Target market for a stock code. */
public enum Market {
    /** A-share (Shanghai/Shenzhen/Beijing) */
    CN,
    /** US stock (NYSE/NASDAQ) */
    US,
    /** Hong Kong stock */
    HK;

    /** Detect market from a raw ticker string. */
    public static Market detect(String raw) {
        if (raw == null || raw.isBlank()) return CN;
        String s = raw.trim().toUpperCase(Locale.ROOT);

        // HK: ends with .HK, or starts with HK prefix, or 5-digit code starting with 0
        if (s.endsWith(".HK")) return HK;
        if (s.startsWith("HK") && s.length() > 2) return HK;
        // 纯数字 1-5 位 → HK（00700/0700/700 — CN 代码恒为 6 位，无冲突；审计 5.3）
        if (s.matches("\\d{1,5}") && s.charAt(0) == '0') return HK;
        if (s.matches("\\d{1,4}")) return HK;

        // Strip trailing market suffix (.N, .O, .SH, .SZ, .BJ) for detection
        String base = s;
        int dot = s.indexOf('.');
        if (dot > 0) base = s.substring(0, dot);

        // US: pure alphabetic ticker (1-5 letters) after stripping suffix
        if (base.matches("[A-Z]{1,5}")) return US;
        // US with dot suffix (.N=NYSE, .O=NASDAQ)
        if (dot > 0 && (s.substring(dot).equals(".N") || s.substring(dot).equals(".O"))) return US;

        // Everything else (6-digit numeric, SH/SZ/BJ prefix) → CN
        return CN;
    }
}
