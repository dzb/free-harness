package com.jujin.agent.analyst;


import java.util.List;
import com.jujin.agent.analyst.AnalystRegistry;
import com.jujin.agent.analyst.analyst.AnalystFundamentals;
import com.jujin.agent.analyst.analyst.AnalystHotMoney;
import com.jujin.agent.analyst.analyst.AnalystLockup;
import com.jujin.agent.analyst.analyst.AnalystMarket;
import com.jujin.agent.analyst.analyst.AnalystNews;
import com.jujin.agent.analyst.analyst.AnalystPolicy;
import com.jujin.agent.analyst.analyst.AnalystSentiment;

/**
 * Canonical analyst role registry — each analyst class owns its own role/label.
 *
 * <p>QualityGate, BullBearDebate, etc. iterate {@link #ALL} instead of
 * hardcoding role name arrays. To add an analyst, implement {@link Analyst}
 * and add its entry here.
 */
public final class AnalystRegistry {

    private AnalystRegistry() {}

    public record Entry(String role, String label) {}

    public static final List<Entry> ALL = List.of(
        e(AnalystMarket.ROLE,       AnalystMarket.LABEL),
        e(AnalystFundamentals.ROLE, AnalystFundamentals.LABEL),
        e(AnalystSentiment.ROLE,    AnalystSentiment.LABEL),
        e(AnalystNews.ROLE,         AnalystNews.LABEL),
        e(AnalystPolicy.ROLE,       AnalystPolicy.LABEL),
        e(AnalystLockup.ROLE,       AnalystLockup.LABEL),
        e(AnalystHotMoney.ROLE,     AnalystHotMoney.LABEL)
    );

    private static Entry e(String role, String label) {
        return new Entry(role, label);
    }

    /**
     * Extract analyst weight from philosophy context text.
     * Parses "分析维度权重: role_market=1.3 role_fundamentals=0.5 ..."
     * Returns 1.0 if not found (equal weight fallback).
     */
    public static double weightFor(String role, String philCtx) {
        if (philCtx == null || philCtx.isBlank()) return 1.0;
        int start = philCtx.indexOf("分析维度权重:");
        if (start < 0) return 1.0;
        int end = philCtx.indexOf("\n", start);
        if (end < 0) end = philCtx.length();
        String line = philCtx.substring(start, end);
        // Find "role=weight" in the line
        String key = role + "=";
        int ki = line.indexOf(key);
        if (ki < 0) return 1.0;
        int vi = ki + key.length();
        int ve = vi;
        while (ve < line.length() && (Character.isDigit(line.charAt(ve)) || line.charAt(ve) == '.'))
            ve++;
        try { return Double.parseDouble(line.substring(vi, ve)); }
        catch (NumberFormatException e) { return 1.0; }
    }
}
