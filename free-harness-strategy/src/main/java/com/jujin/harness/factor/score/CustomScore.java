package com.jujin.harness.factor.score;

import java.util.List;
import java.util.Map;

/** 自定义评分结果（E2 契约骨架）：0–100 分数、覆盖率、缺项与逐项贡献。 */
public record CustomScore(
    double score,
    double coverage,
    List<String> missing,
    Map<String, Double> contributions
) {
    public CustomScore {
        missing = missing == null ? List.of() : List.copyOf(missing);
        contributions = contributions == null ? Map.of() : Map.copyOf(contributions);
    }
}
