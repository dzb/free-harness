package com.jujin.harness.factor.score;

import java.util.List;

/** 自定义评分批处理统计（E3）：结果完整性可观测。 */
public record CustomScoreBatch(
    List<CustomStockScore> scores,
    int scanned,
    int scored,
    int skipped,
    int errors,
    int dbRejected
) {
    public CustomScoreBatch {
        scores = scores == null ? List.of() : List.copyOf(scores);
    }
}
