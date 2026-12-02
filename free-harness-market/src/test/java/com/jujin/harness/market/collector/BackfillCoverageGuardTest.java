package com.jujin.harness.market.collector;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 回填 replace 的覆盖收缩守卫：任一端变窄都必须拒绝整段重写。 */
class BackfillCoverageGuardTest {

    private static final LocalDate JAN = LocalDate.of(2024, 1, 2);
    private static final LocalDate JUN = LocalDate.of(2024, 6, 3);

    @Test
    void rejectsWhenFetchedStartIsLaterThanExisting() {
        assertTrue(DataBackfillService.wouldShrinkCoverage(
            JAN.plusDays(10), JUN, Optional.of(JAN), Optional.of(JUN)));
    }

    @Test
    void rejectsWhenFetchedEndIsEarlierThanExisting() {
        assertTrue(DataBackfillService.wouldShrinkCoverage(
            JAN, JUN.minusDays(10), Optional.of(JAN), Optional.of(JUN)));
    }

    @Test
    void acceptsWhenFetchedCoversExisting() {
        assertFalse(DataBackfillService.wouldShrinkCoverage(
            JAN, JUN, Optional.of(JAN), Optional.of(JUN)));
        assertFalse(DataBackfillService.wouldShrinkCoverage(
            JAN.minusDays(10), JUN.plusDays(10), Optional.of(JAN), Optional.of(JUN)));
    }

    @Test
    void acceptsWhenThereIsNoExistingHistory() {
        assertFalse(DataBackfillService.wouldShrinkCoverage(
            JAN, JUN, Optional.empty(), Optional.empty()));
    }
}
