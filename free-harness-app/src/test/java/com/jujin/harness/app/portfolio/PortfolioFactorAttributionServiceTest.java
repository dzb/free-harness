package com.jujin.harness.app.portfolio;

import com.jujin.harness.strategy.StockScore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PortfolioFactorAttributionServiceTest {

    private static StockScore score(double tech, double value, double coverage,
                                    Map<String, Double> contributions) {
        return new StockScore("600519", "测试", "行业",
            tech, 70, 50, 45, value, 61, 67, 75, 30, 65, 42,
            Map.of(), Map.of("value", coverage), Map.of("value", List.of()),
            Map.of("value", contributions));
    }

    private static AccountTradingService.Holding holding(String code, String value) {
        return new AccountTradingService.Holding(code, code, 100,
            new BigDecimal("10"), new BigDecimal(value));
    }

    @Test
    void weightsDimensionsAndFactorContributionsByMarketValue() {
        var a = score(80, 80, 0.9, Map.of("ROE", 5.0, "PB", -1.0));
        var b = score(60, 60, 0.8, Map.of("ROE", 1.0, "PB", 2.0));
        var out = PortfolioFactorAttributionService.compute(
            List.of(holding("A", "60"), holding("B", "40")),
            Map.of("A", a, "B", b), "value", "value",
            BigDecimal.ZERO, new BigDecimal("100"), List.of());

        assertEquals("portfolio-factor-attribution-v1", out.get("schemaVersion"));
        assertEquals(1.0, ((Number) out.get("investedWeight")).doubleValue(), 1e-9);
        assertEquals(0.0, ((Number) out.get("cashWeight")).doubleValue(), 1e-9);
        assertEquals(72.0, ((Number) out.get("compositeScore")).doubleValue(), 1e-9);
        @SuppressWarnings("unchecked")
        var dims = (Map<String, Double>) out.get("dimensionExposure");
        assertEquals(72.0, dims.get("technical"), 1e-9);
        @SuppressWarnings("unchecked")
        var factors = (Map<String, Double>) out.get("factorAttribution");
        assertEquals(3.4, factors.get("ROE"), 1e-9);
        assertEquals(0.2, factors.get("PB"), 1e-9);
        assertEquals("ROE", factors.keySet().iterator().next(), "largest abs contribution first");
    }

    @Test
    void factorAttributionSortsByAbsoluteContribution() {
        var a = score(80, 80, 0.9, Map.of("POS", 1.0, "NEG", -20.0));
        var out = PortfolioFactorAttributionService.compute(
            List.of(holding("A", "100")), Map.of("A", a), "value", "value",
            BigDecimal.ZERO, new BigDecimal("100"), List.of());
        @SuppressWarnings("unchecked")
        var factors = (Map<String, Double>) out.get("factorAttribution");
        assertEquals("NEG", factors.keySet().iterator().next());
        assertEquals(-20.0, factors.get("NEG"), 1e-9);
    }

    @Test
    void cashWeightAndMissingScoreAreExplicit() {
        var out = PortfolioFactorAttributionService.compute(
            List.of(holding("A", "50")), Map.of(), "value", "value",
            new BigDecimal("50"), new BigDecimal("100"), List.of("A"));

        assertEquals(0.5, ((Number) out.get("cashWeight")).doubleValue(), 1e-9);
        assertEquals(0.5, ((Number) out.get("investedWeight")).doubleValue(), 1e-9);
        assertEquals(0.0, ((Number) out.get("scoredWeight")).doubleValue(), 1e-9);
        assertTrue(((List<?>) out.get("flags")).contains("no-scored-holdings"));
        assertTrue(((List<?>) out.get("flags")).contains("holding-without-score:A"));
        assertFalse((Boolean) ((List<Map<String, Object>>) out.get("positions")).get(0).get("scored"));
        assertNull(out.get("compositeScore"), "no scored holding must not fabricate 0 score");
        assertNull(out.get("coverage"), "no scored holding must not fabricate 0 coverage");
    }

    @Test
    void costFallbackValuationIsFlagged() {
        var h = new AccountTradingService.Holding("A", "A", 100,
            new BigDecimal("10"), new BigDecimal("50"), "cost");
        var out = PortfolioFactorAttributionService.compute(
            List.of(h), Map.of(), "value", "value", BigDecimal.ZERO,
            new BigDecimal("100"), List.of());
        assertTrue(((List<?>) out.get("flags")).contains("market-value-at-cost:A"));
        assertNull(out.get("compositeScore"));
    }
}
