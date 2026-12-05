package com.jujin.harness.market.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StockInfoIndexTest {

    @Test
    void liveAsOfUsesCurrentListingStateNotSnapshotAge() {
        LocalDate today = LocalDate.of(2026, 12, 5);

        assertTrue(StockInfoIndex.useCurrentIndexForLive(today, today, true),
            "实时评分用当前索引：新上市纳入、退市不复活");
        assertTrue(StockInfoIndex.useCurrentIndexForLive(today.minusDays(1), today, true),
            "准实时 asOf 同样看当前上市状态");
        assertFalse(StockInfoIndex.useCurrentIndexForLive(today.minusDays(30), today, true),
            "历史回测仍用历史快照，避免未来函数");
        assertFalse(StockInfoIndex.useCurrentIndexForLive(today, today, false),
            "当前索引不可用时退回历史快照");
    }
}
