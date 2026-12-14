package com.jujin.harness.factor.score;

import com.jujin.harness.strategy.StockFactors;
import java.util.Map;

/** 自定义因子评分（E2 契约骨架）。 */
public interface CustomFactorScorer {

    CustomScore score(StockFactors stockFactors, Map<String, Double> customValues,
                      CustomScoringProfile profile);
}
