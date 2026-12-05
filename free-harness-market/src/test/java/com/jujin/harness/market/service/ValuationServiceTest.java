package com.jujin.harness.market.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
    void expansionAfterEffectiveOnly() {
        var effective = LocalDate.of(2024, 4, 1);
        var actions = List.of(
            new ValuationService.CorpAction(LocalDate.of(2024, 3, 1), null, BigDecimal.ONE));
        assertEquals(0, new BigDecimal("9").compareTo(
            ValuationService.adjustForExpansions(new BigDecimal("9"), effective, actions)));
    }
}
