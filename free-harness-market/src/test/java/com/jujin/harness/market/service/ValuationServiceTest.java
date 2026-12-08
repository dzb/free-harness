package com.jujin.harness.market.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class ValuationServiceTest {

    @Test
    void consecutiveExpansionsMultiplyNotAdd() {
        var effective = LocalDate.of(2024, 4, 1);
        var actions = List.of(
            new ValuationService.CorpAction(LocalDate.of(2024, 6, 1), null, BigDecimal.ONE),
            new ValuationService.CorpAction(LocalDate.of(2025, 6, 1), null, BigDecimal.ONE));

        // 两次 10 送 10 → 股本 ×4，历史 BPS 9 → 2.25
        assertEquals(0, new BigDecimal("2.25").compareTo(
            ValuationService.adjustForExpansions(new BigDecimal("9"), effective, actions)));
    }

    @Test
    void localInterimDividendIsMergedAndCounted() {
        var cutoff = LocalDate.of(2018, 12, 8);
        var local = List.of(
            new ValuationService.CorpAction(LocalDate.of(2026, 4, 30),
                new BigDecimal("1.583"), null),
            new ValuationService.CorpAction(LocalDate.of(2026, 9, 24),
                new BigDecimal("1.038"), null));
        var remote = List.of(
            new ValuationService.CorpAction(LocalDate.of(2026, 4, 30),
                new BigDecimal("1.583"), null),
            new ValuationService.CorpAction(LocalDate.of(2025, 4, 30),
                new BigDecimal("1.185"), null));

        var merged = ValuationService.mergeCorpActions(local, remote, cutoff);
        assertEquals(3, merged.size(), "同除权日去重，补上本地中期分红: " + merged);

        var window = ValuationService.rollingDividendYield(
            merged, LocalDate.of(2026, 12, 8), new BigDecimal("57.36"));
        assertEquals(2, window.count(), "12 个月内应有 2 次现金分红: " + merged);
        assertNotNull(window.yieldPct());
        assertEquals(0, new BigDecimal("4.57").compareTo(window.yieldPct()),
            "1.583 + 1.038 = 2.621 / 57.36 = 4.57%");
    }

    @Test
    void expansionAfterEffectiveOnly() {
        var effective = LocalDate.of(2024, 4, 1);
        var actions = List.of(
            new ValuationService.CorpAction(LocalDate.of(2024, 3, 1), null, BigDecimal.ONE));
        assertEquals(0, new BigDecimal("9").compareTo(
            ValuationService.adjustForExpansions(new BigDecimal("9"), effective, actions)));
    }
}
