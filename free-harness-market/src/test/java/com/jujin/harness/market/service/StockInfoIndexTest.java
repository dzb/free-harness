package com.jujin.harness.market.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StockInfoIndexTest {

    @Test
    void staleSnapshotFallsBackOnlyForLiveAsOf() {
        LocalDate today = LocalDate.of(2026, 12, 5);
        LocalDate oldSnapshot = LocalDate.of(2024, 1, 2);

        assertTrue(StockInfoIndex.shouldFallbackToCurrent(oldSnapshot, today, today),
            "实时评分不能用两年前的成员快照");
        assertTrue(StockInfoIndex.shouldFallbackToCurrent(oldSnapshot, today.minusDays(1), today),
            "准实时 asOf 同样回退");
        assertFalse(StockInfoIndex.shouldFallbackToCurrent(oldSnapshot, today.minusDays(30), today),
            "历史回测仍用历史快照，避免未来函数");
        assertFalse(StockInfoIndex.shouldFallbackToCurrent(today.minusDays(3), today, today),
            "7 天内的快照足够新");
    }
}
