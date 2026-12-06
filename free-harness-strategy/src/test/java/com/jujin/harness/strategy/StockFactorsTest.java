package com.jujin.harness.strategy;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;


class StockFactorsTest {

    @Test
    void missingFactorsCountAsNeutralNotAsZeroWeight() {
        var values = new EnumMap<Factor, Double>(Factor.class);
        values.put(Factor.MOMENTUM, 100.0);
        var factors = StockFactors.of(values);
        var weights = Map.of(Factor.MOMENTUM, 1.0, Factor.ROE, 1.0);

        // MOMENTUM 的 +50 偏差只能占一半权重；缺失的 ROE 按中性 50 计入分母
        assertEquals(75.0, factors.score(weights), 0.0001);
        var detail = factors.scoreDetail(weights);
        assertEquals(0.5, detail.coverage(), 1e-9);
        assertEquals(List.of(Factor.ROE), detail.missing());
        assertEquals(25.0, detail.contributions().get(Factor.MOMENTUM), 1e-9);
    }

    @Test
    void stockScoreExposesFactorContributions() {
        var full = new EnumMap<Factor, Double>(Factor.class);
        for (var f : Factor.values()) full.put(f, 50.0);
        full.put(Factor.MOMENTUM, 100.0);
        var score = ScoringProfile.GARP.score(StockFactors.of(full));
        var stock = StockScore.fromFactors("600519", "测试", StockFactors.of(full));
        assertFalse(stock.factorContributions().isEmpty());
        assertTrue(stock.factorContributions().get("garp").containsKey("MOMENTUM"));
        assertTrue(score > 50, "贡献归因不应改变综合分");
    }

    @Test
    void sparseGarpNoLongerScoresExtreme() {
        var sparse = new EnumMap<Factor, Double>(Factor.class);
        sparse.put(Factor.EPS_GROWTH, 100.0);
        sparse.put(Factor.CHIP_PROFIT, 50.0);
        sparse.put(Factor.OVERHEAD_PRESSURE, 50.0);
        var sparseScore = ScoringProfile.GARP.score(StockFactors.of(sparse));

        var full = new EnumMap<Factor, Double>(sparse);
        for (var f : Factor.values()) full.putIfAbsent(f, 50.0);
        var fullScore = ScoringProfile.GARP.score(StockFactors.of(full));

        assertEquals(fullScore, sparseScore, 1e-9,
            "缺项按中性计入后，稀疏输入不应被放大成极端分");
        assertTrue(sparseScore < 70, "稀疏 GARP 分数不应接近 100，实际 " + sparseScore);
    }
}
