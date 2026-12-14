package com.jujin.harness.factor.score;

import java.util.Map;

/**
 * 自定义评分画像（E2 契约骨架）：权重键为内置 Factor 名或 custom:<id>@vN。
 */
public record CustomScoringProfile(String id, String name, Map<String, Double> weights) {
    public CustomScoringProfile {
        weights = weights == null ? Map.of() : Map.copyOf(weights);
    }
}
