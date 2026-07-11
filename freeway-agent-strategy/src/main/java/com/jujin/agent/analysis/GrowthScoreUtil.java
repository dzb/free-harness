package com.jujin.agent.analysis;

import java.util.List;

/**
 * GARP 成长性评分 — 基于财报数据的营收/利润增长率和估值合理性。
 *
 * <p>需要基本面数据中的 revenue、netProfit、eps 和时间序列。
 * 输入格式: FundamentalsCache 返回的 "营收:... 净利:... ROE:... EPS:..." 字符串。
 */
public final class GrowthScoreUtil {

    private GrowthScoreUtil() {}

    /**
     * 从两条相邻季报计算营收增长率得分 (0-100, 基准 50)。
     * @param current 当前季报字符串
     * @param prev    上年同期季报字符串（YoY）
     */
    public static double scoreRevenueGrowth(String current, String prev) {
        double curRev = parseValue(current, "营收:");
        double prevRev = parseValue(prev, "营收:");
        if (curRev <= 0 || prevRev <= 0) return 50;
        double growth = (curRev - prevRev) / prevRev * 100;  // %

        double score = 50;
        if (growth > 30) score += 25;
        else if (growth > 20) score += 18;
        else if (growth > 10) score += 10;
        else if (growth > 5) score += 3;
        else if (growth > 0) score -= 2;
        else if (growth > -10) score -= 10;
        else score -= 20;

        return clamp(score);
    }

    /**
     * 从两条相邻季报计算盈利增长率得分 (0-100, 基准 50)。
     */
    public static double scoreEarningsGrowth(String current, String prev) {
        double curProfit = parseValue(current, "净利:");
        double prevProfit = parseValue(prev, "净利:");
        if (curProfit <= 0 || prevProfit <= 0) return 50;
        double growth = (curProfit - prevProfit) / prevProfit * 100;

        double score = 50;
        if (growth > 25) score += 25;
        else if (growth > 15) score += 18;
        else if (growth > 10) score += 10;
        else if (growth > 5) score += 3;
        else if (growth > 0) score -= 5;
        else score -= 15;

        return clamp(score);
    }

    /**
     * PEG 估值合理性得分 (0-100, 基准 50)。
     *
     * @param currentPrice 当前股价
     * @param current 最新季报
     * @param prev    上年同期季报
     */
    public static double scorePEG(double currentPrice, String current, String prev) {
        double eps = parseValue(current, "EPS:");
        double prevEps = parseValue(prev, "EPS:");
        if (eps <= 0 || prevEps <= 0 || currentPrice <= 0) return 50;

        double pe = currentPrice / eps;              // 单季 PE (≈ trailing PE / 4)
        double growth = (eps - prevEps) / prevEps * 100;
        if (growth <= 0) growth = 1;                  // 避免除零和负 PEG

        double peg = pe / growth;

        double score = 50;
        if (peg < 0.5) score += 25;       // 极度低估
        else if (peg < 1.0) score += 18;  // PEG < 1 → 便宜
        else if (peg < 1.5) score += 10;  // 合理
        else if (peg < 2.0) score += 3;   // 略贵
        else if (peg > 3.0) score -= 15;  // 贵
        else if (peg > 2.0) score -= 5;

        // ROE 加权
        double roe = parseValue(current, "ROE:");
        if (roe > 20) score += 10;
        else if (roe > 15) score += 5;
        else if (roe > 10) score += 2;
        else if (roe < 0) score -= 10;

        return clamp(score);
    }

    // ── 工具 ──────────────────────────────────────────

    private static double parseValue(String text, String prefix) {
        if (text == null || text.isBlank()) return 0;
        int idx = text.indexOf(prefix);
        if (idx < 0) return 0;
        int start = idx + prefix.length();
        while (start < text.length() && (text.charAt(start) == ' ' || text.charAt(start) == ':'))
            start++;
        var sb = new StringBuilder();
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isDigit(c) || c == '.' || c == '-') sb.append(c);
            else break;
        }
        try { return Double.parseDouble(sb.toString()); }
        catch (NumberFormatException e) { return 0; }
    }

    private static double clamp(double v) { return Math.max(0, Math.min(100, v)); }
}
