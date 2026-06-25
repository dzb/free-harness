package com.jujin.freeway.agent.data;

import java.util.Locale;

/**
 * Normalizes A-share stock codes to a canonical 6-digit form.
 * Accepts: 688017, SH688017, sh688017, 688017.SH, 688017.sh → 688017
 */
public final class TickerNormalizer {

    private TickerNormalizer() {}

    public static String normalize(String input) {
        if (input == null || input.isBlank()) return "";
        String s = input.trim().toUpperCase(Locale.ROOT);
        int dot = s.indexOf('.');
        if (dot > 0) s = s.substring(0, dot);
        if (s.length() > 6 && (s.startsWith("SH") || s.startsWith("SZ") || s.startsWith("BJ"))) {
            s = s.substring(2);
        }
        return s.length() == 6 ? s : "";
    }

    public static String marketPrefix(String code) {
        if (code.startsWith("6") || code.startsWith("9")) return "sh";
        if (code.startsWith("8")) return "bj";
        return "sz";
    }

    public static String qualified(String code) {
        return marketPrefix(code) + code;
    }
}
