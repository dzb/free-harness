package com.jujin.harness.factor.dsl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FactorDslResearchEvidenceTest {

    @TempDir
    Path dir;

    /** 25 codes; price = (i+1) * (1 + 0.001*(i+1))^t, so higher price -> higher forward return. */
    private static final class PriceProvider implements FactorDataProvider {
        final List<String> codes = new ArrayList<>();
        final List<String> dates = new ArrayList<>();
        final double[][] price;

        PriceProvider() {
            for (int i = 0; i < 25; i++) codes.add(String.format("c%02d", i));
            var d = LocalDate.of(2024, 1, 1);
            for (int t = 0; t < 100; t++) dates.add(d.plusDays(t).toString());
            price = new double[dates.size()][codes.size()];
            for (int t = 0; t < dates.size(); t++) {
                for (int i = 0; i < codes.size(); i++) {
                    price[t][i] = (i + 1) * Math.pow(1.0 + 0.001 * (i + 1), t);
                }
            }
        }

        @Override public List<String> tradingDates(String start, String end) {
            return dates.stream().filter(d -> d.compareTo(start) >= 0 && d.compareTo(end) <= 0).toList();
        }
        @Override public List<String> universeCodes(int limit) {
            return codes.subList(0, Math.min(limit, codes.size()));
        }
        @Override public Double value(String code, String date, String field) {
            if (!"close".equals(field)) return null;
            int t = dates.indexOf(date), i = codes.indexOf(code);
            return t < 0 || i < 0 ? null : price[t][i];
        }
        @Override public String category(String code, String date, String field) { return null; }
        @Override public List<Double> series(String code, String date, String field, int n) {
            return List.of();
        }
    }

    @Test
    void positiveMonotonicFactorShowsRankIcBucketsAndTurnover() {
        var p = new PriceProvider();
        var registry = new FactorDslRegistry(dir);
        var svc = new FactorDslValidationService(registry, p);
        String start = p.dates.get(0), end = p.dates.get(79);
        var report = svc.validate("factor f { value: close; normalize: rank; }", null, Map.of(),
            start, end, null, null, null, List.of(5, 20));
        assertTrue(Boolean.TRUE.equals(report.get("ok")), report.toString());
        @SuppressWarnings("unchecked")
        var research = (Map<String, Object>) report.get("research");
        assertNotNull(research);
        assertEquals(14, ((Number) research.get("tests")).intValue());
        @SuppressWarnings("unchecked")
        var by = (Map<String, Map<String, Object>>) research.get("byHorizon");
        for (String h : List.of("5", "20")) {
            var r = by.get(h);
            assertEquals(80, ((Number) r.get("icDays")).intValue());
            assertTrue(((Number) r.get("rankIcMean")).doubleValue() > 0.99,
                "monotonic price/future-return relation: " + r);
            assertTrue(((Number) r.get("positiveIcRatio")).doubleValue() > 0.99);
            assertTrue((Boolean) r.get("monotonic"));
            assertTrue(((Number) r.get("topMinusBottom")).doubleValue() > 0.0);
            assertEquals(0.0, ((Number) r.get("turnoverTopQuantile")).doubleValue(), 1e-9,
                "constant cross-sectional ordering has no top-bucket turnover");
            assertEquals(80, ((List<?>) r.get("yearStability")).size() == 1
                ? ((Number) ((Map<?, ?>) ((List<?>) r.get("yearStability")).get(0)).get("days")).intValue()
                : -1);
        }
    }
}
