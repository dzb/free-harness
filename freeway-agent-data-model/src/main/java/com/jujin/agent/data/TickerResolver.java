package com.jujin.agent.data;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves stock names to codes. Lazy-populated from successful lookups.
 */
public final class TickerResolver {

    private static final Map<String, String> NAME_TO_CODE = new ConcurrentHashMap<>();

    static { 
        // Seed with common names
        NAME_TO_CODE.put("贵州茅台", "600519");
        NAME_TO_CODE.put("五粮液", "000858");
        NAME_TO_CODE.put("中国平安", "601318");
        NAME_TO_CODE.put("招商银行", "600036");
        NAME_TO_CODE.put("美的集团", "000333");
        NAME_TO_CODE.put("宁德时代", "300750");
        NAME_TO_CODE.put("立讯精密", "002475");
        NAME_TO_CODE.put("药明康德", "603259");
        NAME_TO_CODE.put("山西汾酒", "600809");
        NAME_TO_CODE.put("绿的谐波", "688017");
    }

    private TickerResolver() {}

    /**
     * Resolve ticker input — accepts 6-digit code, SH/SZ prefix, .SH suffix, or Chinese name.
     * Returns pure 6-digit code or null if unresolvable.
     */
    public static String resolve(String input) {
        if (input == null || input.isBlank()) return null;
        String s = input.trim();

        // Pure 6-digit code
        if (s.matches("[0-9]{6}")) return s;

        // SH/SZ prefixed or .SH suffix
        String normalized = TickerNormalizer.normalize(s);
        if (!normalized.isEmpty()) return normalized;

        // Chinese name — exact match
        if (NAME_TO_CODE.containsKey(s)) return NAME_TO_CODE.get(s);

        // Chinese name — fuzzy match
        for (var e : NAME_TO_CODE.entrySet()) {
            if (e.getKey().contains(s) || s.contains(e.getKey())) return e.getValue();
        }

        return null;
    }

    /** Get all cached names (for search). */
    public static List<String> allNames() {
        return new ArrayList<>(NAME_TO_CODE.keySet());
    }

    /** Cache a name→code mapping for future lookups. */
    public static void cache(String name, String code) {
        if (name != null && code != null && name.length() > 1) {
            NAME_TO_CODE.putIfAbsent(name, code);
        }
    }
}
