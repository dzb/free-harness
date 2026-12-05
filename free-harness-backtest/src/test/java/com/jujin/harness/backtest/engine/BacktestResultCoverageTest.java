package com.jujin.harness.backtest.engine;

import com.jujin.harness.backtest.report.BacktestMetrics;
import com.jujin.harness.market.service.FactorCoverage;
import com.jujin.harness.market.service.UniverseCoverage;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 回测结果必须显式带宇宙覆盖度，不能默认声称无偏。 */
class BacktestResultCoverageTest {

    private static final BacktestMetrics METRICS = new BacktestMetrics(
        0.1, 0.1, 0.05, 0.05, 1.0, 1.2, 0.08, 1.2, 0.55, 0.5, 10, 3);

    @Test
    void legacyConstructorDefaultsToUnknownCoverage() {
        var r = new BacktestResult(
            BacktestConfig.standard(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31)),
            "aigu", List.of(), METRICS);
        assertEquals(UniverseCoverage.Status.UNKNOWN, r.universeCoverage().status());
        assertEquals(FactorCoverage.Status.UNKNOWN, r.factorCoverage().status());
        var json = r.toJson();
        @SuppressWarnings("unchecked")
        var cov = (Map<String, Object>) json.get("universeCoverage");
        assertEquals("UNKNOWN", cov.get("status"));
        @SuppressWarnings("unchecked")
        var fc = (Map<String, Object>) json.get("factorCoverage");
        assertEquals("UNKNOWN", fc.get("status"));
    }

    @Test
    void factorCoverageSurvivesSerialization() {
        var fc = FactorCoverage.of(100, 97, List.of("600000", "600001", "600002"));
        var r = new BacktestResult(
            BacktestConfig.standard(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31)),
            "aigu", List.of(), METRICS).withFactorCoverage(fc);
        @SuppressWarnings("unchecked")
        var json = (Map<String, Object>) r.toJson().get("factorCoverage");
        assertEquals("PARTIAL", json.get("status"));
        assertEquals(97, json.get("covered"));
        assertEquals(List.of("600000", "600001", "600002"), json.get("missingSample"));
    }

    @Test
    void coverageSurvivesSerialization() {
        var coverage = new UniverseCoverage(UniverseCoverage.Status.PARTIAL,
            LocalDate.of(2026, 6, 1), LocalDate.of(2026, 12, 1),
            "前段存在幸存者偏差");
        var r = new BacktestResult(
            BacktestConfig.standard(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31)),
            "aigu", List.of(), METRICS).withUniverseCoverage(coverage);
        @SuppressWarnings("unchecked")
        var cov = (Map<String, Object>) r.toJson().get("universeCoverage");
        assertEquals("PARTIAL", cov.get("status"));
        assertEquals("2026-06-01", cov.get("firstSnapshot"));
        assertTrue(String.valueOf(cov.get("note")).contains("幸存者偏差"));
    }
}
