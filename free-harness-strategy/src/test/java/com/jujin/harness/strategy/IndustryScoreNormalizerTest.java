package com.jujin.harness.strategy;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IndustryScoreNormalizerTest {

    private static StockScore score(String code, double total, double valuation) {
        return new StockScore(code, code, "行业A",
            total, total, total, total, total, total, total, valuation, 0, total);
    }

    private static StockScore score(String code, double total, double valuation,
                                    double pe, double pb, double ps) {
        return new StockScore(code, code, "行业A",
            total, total, total, total, total, total, total, valuation, 0, total, 0,
            java.util.Map.of(Factor.PE, pe, Factor.PB, pb, Factor.PS, ps));
    }

    private static List<Map.Entry<StockScore, Double>> entries(double... totals) {
        var out = new ArrayList<Map.Entry<StockScore, Double>>();
        for (int i = 0; i < totals.length; i++) {
            out.add(new java.util.AbstractMap.SimpleEntry<>(
                score("60000" + i, totals[i], 50), totals[i]));
        }
        return out;
    }

    @Test
    void sameValuationDoesNotInvertQualityOrder() {
        var result = IndustryScoreNormalizer.normalize(entries(40, 40, 40, 75, 90),
            code -> List.of("行业A"));
        assertEquals(75.0, result.get(3).getValue(), 1e-9);
        assertEquals(90.0, result.get(4).getValue(), 1e-9);
        assertTrue(result.get(4).getValue() > result.get(3).getValue(),
            "90 分不应因同行中位数排到 75 分后面");
    }

    @Test
    void relativeValuationIsTheOnlyPenalty() {
        var rows = new ArrayList<Map.Entry<StockScore, Double>>();
        rows.add(new java.util.AbstractMap.SimpleEntry<>(score("600001", 90, 40), 90.0));
        rows.add(new java.util.AbstractMap.SimpleEntry<>(score("600002", 75, 60), 75.0));
        for (int i = 3; i <= 5; i++)
            rows.add(new java.util.AbstractMap.SimpleEntry<>(score("60000" + i, 50, 50), 50.0));

        var result = IndustryScoreNormalizer.normalize(rows, code -> List.of("行业A"));
        assertEquals(89.0, result.get(0).getValue(), 1e-9, "便宜 10 分只扣 1 分");
        assertEquals(75.0, result.get(1).getValue(), 1e-9, "不便宜于中位数的股票不扣分");
    }

    @Test
    void pePbPsUseIndependentPercentiles() {
        var rows = new ArrayList<Map.Entry<StockScore, Double>>();
        rows.add(new java.util.AbstractMap.SimpleEntry<>(score("600001", 90, 50, 90, 50, 50), 90.0));
        rows.add(new java.util.AbstractMap.SimpleEntry<>(score("600002", 90, 50, 50, 50, 50), 90.0));
        for (int i = 3; i <= 5; i++)
            rows.add(new java.util.AbstractMap.SimpleEntry<>(score("60000" + i, 50, 50, 50, 50, 50), 50.0));

        var result = IndustryScoreNormalizer.normalize(rows, code -> List.of("行业A"));
        double highPe = result.get(0).getValue();
        double neutral = result.get(1).getValue();
        assertTrue(highPe < neutral, "PE 高于同行应单独扣分: " + highPe + " < " + neutral);
        assertEquals(90.0, neutral, 1e-9, "三个估值因子都不高时不应扣分");
    }

    @Test
    void unknownIndustryOrSmallGroupStaysUnchanged() {
        var result = IndustryScoreNormalizer.normalize(entries(40, 90),
            code -> List.of());
        assertEquals(40.0, result.get(0).getValue(), 1e-9);
        assertEquals(90.0, result.get(1).getValue(), 1e-9);
    }
}
