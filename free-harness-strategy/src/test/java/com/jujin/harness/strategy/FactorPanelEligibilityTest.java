package com.jujin.harness.strategy;

import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 面板资格：只服务已收盘的历史交易日，当日/未来一律实时计算。 */
class FactorPanelEligibilityTest {

    @Test
    void onlyDatesBeforeTodayAreEligible() {
        LocalDate today = TimeUtils.nowCn();
        assertTrue(BatchFactorPipeline.panelEligible(today.minusDays(1)));
        assertFalse(BatchFactorPipeline.panelEligible(today));
        assertFalse(BatchFactorPipeline.panelEligible(today.plusDays(1)));
        assertFalse(BatchFactorPipeline.panelEligible(null));
    }
}
