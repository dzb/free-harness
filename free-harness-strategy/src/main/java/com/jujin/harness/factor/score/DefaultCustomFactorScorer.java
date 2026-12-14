package com.jujin.harness.factor.score;

import com.jujin.harness.strategy.Factor;
import com.jujin.harness.strategy.StockFactors;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 默认自定义评分：内置 Factor 权重 + custom:<id>@vN 权重，中性 50 基线。
 *
 * <p>公式与 {@link StockFactors#scoreDetail} 一致：50 + Σw(v−50)/Σ|w|，clamp 0–100。
 */
public final class DefaultCustomFactorScorer implements CustomFactorScorer {

    public DefaultCustomFactorScorer() {}

    @Override
    public CustomScore score(StockFactors stockFactors, Map<String, Double> customValues,
                             CustomScoringProfile profile) {
        if (stockFactors == null || profile == null) {
            throw new IllegalArgumentException("score 参数不能为空");
        }
        var weights = profile.weights();
        if (weights == null || weights.isEmpty()) {
            return new CustomScore(50.0, 1.0, java.util.List.of(), Map.of());
        }
        Map<String, Double> customs = customValues == null ? Map.of() : customValues;
        double total = 0, available = 0, rawSum = 0;
        var missing = new ArrayList<String>();
        var contributions = new LinkedHashMap<String, Double>();
        for (var e : weights.entrySet()) {
            String key = e.getKey();
            Double w = e.getValue();
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("权重键不能为空");
            }
            if (w == null || !Double.isFinite(w) || w == 0) {
                throw new IllegalArgumentException("权重必须是非有限外且非 0: " + key);
            }
            total += Math.abs(w);
            double v;
            if (key.startsWith("custom:")) {
                Double cv = customs.get(key);
                if (cv == null) {
                    missing.add(key);
                    v = Factor.NEUTRAL;
                } else {
                    if (!Double.isFinite(cv) || cv < 0 || cv > 100) {
                        throw new IllegalArgumentException(
                            "自定义因子值需在 0–100: " + key + "=" + cv);
                    }
                    v = cv;
                    available += Math.abs(w);
                }
            } else {
                Factor f = parseFactor(key);
                v = stockFactors.get(f);
                if (stockFactors.has(f)) available += Math.abs(w);
                else missing.add(key);
            }
            double contribution = w * (v - Factor.NEUTRAL);
            rawSum += contribution;
            contributions.put(key, contribution);
        }
        if (total == 0) {
            return new CustomScore(50.0, 1.0, java.util.List.of(), Map.of());
        }
        for (var e : contributions.entrySet()) {
            e.setValue(e.getValue() / total);
        }
        double score = clamp(50.0 + rawSum / total);
        return new CustomScore(score, available / total, java.util.List.copyOf(missing),
            Map.copyOf(contributions));
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }

    private static Factor parseFactor(String key) {
        try {
            return Factor.valueOf(key.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知权重键（非 Factor 且非 custom:）: " + key);
        }
    }
}
