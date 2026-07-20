package com.jujin.agent.strategy;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一只股票的完整评分结果。
 *
 * <p>四个维度分 + 三种风格综合分，消费端按需排序。
 */
public record StockScore(
        String code,
        String name,
        String industry,
        double techScore,
        double fundamentalScore,
        double sentimentScore,
        double flowScore,
        double valueScore,
        double momentumScore,
        double garpScore,
        double valuationScore,
        double roadmapStage   // 路线图阶段 0-80
) {
    /** 按策略名获取对应的综合分。 */
    public double compositeFor(String strategy) {
        if (strategy == null) return valueScore;
        return switch (strategy.toLowerCase()) {
            case "momentum" -> momentumScore;
            case "garp"     -> garpScore;
            default         -> valueScore;
        };
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", code);
        m.put("name", name);
        m.put("industry", industry);
        m.put("techScore", techScore);
        m.put("fundamentalScore", fundamentalScore);
        m.put("sentimentScore", sentimentScore);
        m.put("flowScore", flowScore);
        m.put("valueScore", valueScore);
        m.put("momentumScore", momentumScore);
        m.put("garpScore", garpScore);
        m.put("valuationScore", valuationScore);
        m.put("roadmapStage", roadmapStage);
        return m;
    }
}
