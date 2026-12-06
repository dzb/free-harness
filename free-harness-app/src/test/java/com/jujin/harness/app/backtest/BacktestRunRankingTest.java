package com.jujin.harness.app.backtest;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** B2：截断/停止的回测不得进入排名。 */
class BacktestRunRankingTest {

    private static BacktestRunService.Job job(String status, Map<String, Object> result) {
        return new BacktestRunService.Job("bt-1", "value", "2025-01-01", "2025-06-30",
            1_000_000, status, "2026-12-07T00:00:00Z", null, result, null);
    }

    @Test
    void calibrationReportRecordsStopThreshold() {
        var report = new ParameterCalibrationService.CalibrationReport(
            "cal-1", "value", "2025-01-01", "2025-06-30", 1, 1, 0, 10, java.util.List.of(), 0.2);
        assertEquals(0.2, ((Number) report.toJson().get("maxDrawdownPct")).doubleValue(), 1e-9);
    }

    @Test
    void onlyCompletedUntruncatedResultsAreRankable() {
        assertTrue(job("completed", Map.of("outcome", Map.of("completed", true))).rankingEligible());
        assertTrue(job("completed", null).rankingEligible(), "库回读无完整结果时按 completed 判断");
        assertFalse(job("stopped", Map.of("outcome", Map.of("completed", false))).rankingEligible());
        assertFalse(job("completed", Map.of("outcome", Map.of("completed", false))).rankingEligible());
        assertFalse(job("failed", null).rankingEligible());
    }
}
