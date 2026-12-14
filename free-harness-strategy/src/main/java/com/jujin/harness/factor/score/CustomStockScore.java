package com.jujin.harness.factor.score;

import java.util.List;

/** 自定义评分筛选结果行（E3）。 */
public record CustomStockScore(String code, String name, double score, double coverage,
                               List<String> missing) {
    public CustomStockScore {
        missing = missing == null ? List.of() : List.copyOf(missing);
    }
}
