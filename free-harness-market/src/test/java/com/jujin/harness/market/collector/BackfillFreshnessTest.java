package com.jujin.harness.market.collector;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BackfillFreshnessTest {

    @Test
    void expectedLatestReportFollowsAStockDeadlines() {
        assertEquals(LocalDate.of(2026, 9, 30),
            DataBackfillService.expectedLatestReportDate(LocalDate.of(2026, 12, 7)));
        assertEquals(LocalDate.of(2026, 6, 30),
            DataBackfillService.expectedLatestReportDate(LocalDate.of(2026, 9, 15)));
        assertEquals(LocalDate.of(2026, 3, 31),
            DataBackfillService.expectedLatestReportDate(LocalDate.of(2026, 5, 10)));
        assertEquals(LocalDate.of(2025, 9, 30),
            DataBackfillService.expectedLatestReportDate(LocalDate.of(2026, 2, 1)));
    }

    @Test
    void quarterCountMatchesCoverageBasis() {
        assertEquals(28, DataBackfillService.quartersBetween(
            LocalDate.of(2019, 12, 31), LocalDate.of(2026, 9, 30)));
        assertEquals(1, DataBackfillService.quartersBetween(
            LocalDate.of(2026, 9, 30), LocalDate.of(2026, 9, 30)));
    }
}
