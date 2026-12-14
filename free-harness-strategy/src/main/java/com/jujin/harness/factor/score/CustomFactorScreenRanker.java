package com.jujin.harness.factor.score;

import java.util.List;

/** 自定义因子筛选排序（E5a）：coverage/score 过滤 + score 降序 + limit。 */
public final class CustomFactorScreenRanker {

    private CustomFactorScreenRanker() {}

    public static List<CustomStockScore> rank(List<CustomStockScore> scores,
                                              double minCoverage, double minScore,
                                              int limit) {
        if (scores == null || scores.isEmpty() || limit <= 0) return List.of();
        var qualified = scores.stream()
            .filter(s -> s != null && Double.isFinite(s.score())
                && Double.isFinite(s.coverage())
                && s.coverage() >= minCoverage && s.score() >= minScore)
            .sorted((a, b) -> Double.compare(b.score(), a.score()))
            .toList();
        return qualified.size() <= limit ? qualified : qualified.subList(0, limit);
    }
}
