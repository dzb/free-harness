package com.jujin.agent.strategy;

import java.util.List;

/**
 * 评分共享工具 — 基本面评分 + 情绪评分。
 * 与 TechScoreUtil 互补，确保回测和实时评分用同一套逻辑。
 */
public final class ScoreUtils {

    private ScoreUtils() {}

    /**
     * 基本面评分 (0-100, 基准 50)。
     * 输入格式: "ROE:15.5 净利:2000000000 营收:10000000000"
     */
    public static double scoreFundamental(String cached) {
        if (cached == null || cached.isBlank()) return 40;

        double score = 50;
        double roe = extractDouble(cached, "ROE:");
        double netProfit = extractDouble(cached, "净利:");
        double revenue = extractDouble(cached, "营收:");

        // ROE (最多 ±25)
        if (roe > 20) score += 25;
        else if (roe > 15) score += 18;
        else if (roe > 10) score += 10;
        else if (roe > 5) score += 3;
        else if (roe > 0) score -= 5;
        else score -= 15;

        // 净利润 亿 (最多 ±15)
        double netYi = netProfit / 100_000_000;
        if (netYi > 100) score += 15;
        else if (netYi > 20) score += 10;
        else if (netYi > 5) score += 5;
        else if (netYi > 0) score += 1;
        else score -= 10;

        // 营收 亿 (最多 +8)
        double revYi = revenue / 100_000_000;
        if (revYi > 1000) score += 8;
        else if (revYi > 100) score += 5;
        else if (revYi > 10) score += 2;

        return clamp(score);
    }

    /**
     * 情绪评分 (0-100, 基准 50)。
     * 输入为新闻标题+摘要列表，通过关键词匹配判断正负。
     */
    public static double scoreSentiment(List<String> news) {
        if (news == null || news.isEmpty()) return 50;

        double score = 50;
        int total = news.size();
        int positive = 0, negative = 0;

        for (String item : news) {
            String lower = item.toLowerCase();
            if (containsAny(lower, "涨停", "大涨", "突破", "利好", "增长", "盈利", "中标", "合同", "创新高"))
                positive++;
            if (containsAny(lower, "跌停", "大跌", "亏损", "利空", "减持", "违规", "处罚", "立案", "风险"))
                negative++;
        }

        // 新闻热度
        if (total >= 10) score += 15;
        else if (total >= 5) score += 10;
        else if (total >= 2) score += 5;

        // 情感倾向
        double posRatio = total > 0 ? (double) positive / total : 0;
        double negRatio = total > 0 ? (double) negative / total : 0;
        if (posRatio > 0.5) score += 20;
        else if (posRatio > 0.3) score += 10;
        else if (posRatio > 0.1) score += 3;
        if (negRatio > 0.3) score -= 15;
        else if (negRatio > 0.1) score -= 5;

        return clamp(score);
    }

    // ═══════════════════════════════════════════════════════════
    // 工具（从 BatchScoreEngine 移出）
    // ═══════════════════════════════════════════════════════════

    static double extractDouble(String text, String prefix) {
        if (text == null) return 0;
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

    static boolean containsAny(String text, String... keywords) {
        for (var kw : keywords) {
            if (text.contains(kw)) return true;
        }
        return false;
    }

    /**
     * 流动性评分 (0-100, 基准 50)，使用默认阈值。
     */
    public static double scoreLiquidity(List<? extends com.jujin.agent.data.KLineBar> bars) {
        return scoreLiquidity(bars, 0.3);
    }

    /**
     * 流动性评分 (0-100, 基准 50)。
     * 基于成交量变化率作为换手率的代理。
     *
     * @param liquidityFloor 缩量地板阈值 (默认 0.3, 低于此值扣流动性)
     */
    public static double scoreLiquidity(List<? extends com.jujin.agent.data.KLineBar> bars,
                                         double liquidityFloor) {
        if (bars == null || bars.size() < 20) return 50;
        int n = bars.size();
        double todayVol = bars.get(n - 1).volume();
        double avgVol20 = avgVolume(bars, 20);
        double avgVol60 = avgVolume(bars, 60);
        if (avgVol20 <= 0) return 50;

        double score = 50;
        double vr20 = todayVol / avgVol20;
        double vr60 = avgVol60 > 0 ? avgVol20 / avgVol60 : 1.0;

        // TODO: 参数化其余阈值
        if (vr20 > 2.0) score += 15;
        else if (vr20 > 1.5) score += 10;
        else if (vr20 > 1.0) score += 5;
        else if (vr20 < liquidityFloor) score -= 10;
        else if (vr20 < 0.5) score -= 5;

        if (vr60 > 1.5) score += 5;
        else if (vr60 < 0.5) score -= 5;

        return clamp(score);
    }

    private static double avgVolume(List<? extends com.jujin.agent.data.KLineBar> bars, int period) {
        int n = bars.size();
        double sum = 0; int count = 0;
        for (int i = Math.max(0, n - period); i < n; i++) {
            sum += bars.get(i).volume(); count++;
        }
        return count > 0 ? sum / count : 0;
    }

    static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }
}
