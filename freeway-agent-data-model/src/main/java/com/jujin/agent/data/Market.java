package com.jujin.agent.data;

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
        // 5-digit numeric starting with 0 → HK (00700, 09988)
        if (s.matches("\\d{5}") && s.startsWith("0")) return HK;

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
