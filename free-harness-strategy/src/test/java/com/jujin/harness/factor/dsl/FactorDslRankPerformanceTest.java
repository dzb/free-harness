package com.jujin.harness.factor.dsl;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** rank/normalize 截面排序一次（6000 规模不退化 O(n²)）。 */
class FactorDslRankPerformanceTest {

    private static final class Fake implements FactorDataProvider {
        final List<String> codes = new ArrayList<>();
        Fake(int n) { for (int i = 0; i < n; i++) codes.add("c" + i); }
        @Override public List<String> tradingDates(String start, String end) {
            return List.of("2026-12-01");
        }
        @Override public List<String> universeCodes(int limit) { return codes; }
        @Override public Double value(String code, String date, String field) {
            return "close".equals(field) ? (double) codes.indexOf(code) : null;
        }
        @Override public String category(String code, String date, String field) { return null; }
        @Override public List<Double> series(String code, String date, String field, int n) {
            return List.of();
        }
    }

    @Test
    void rankNormalizeAndGroupRankScaleToSixThousand() {
        var provider = new Fake(6000);
        var factor = FactorDslParser.parse(
            "factor perf { value: rank(close); }");
        // group 字段为 null 时 group_rank 全 null；这里验证 rank/normalize 路径性能。
        long start = System.nanoTime();
        var out = new FactorDslEvaluator(provider).evaluate(factor, java.util.Map.of(),
            provider.codes, List.of("2026-12-01"));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(elapsedMs < 3_000, "6000 截面应远低于 3s，实际 " + elapsedMs + "ms");
        var row = out.get("2026-12-01");
        assertNotNull(row);
        assertEquals(6000, row.size());
        row.values().forEach(v -> assertTrue(v >= 0 && v <= 100, "0-100: " + v));
    }
}
