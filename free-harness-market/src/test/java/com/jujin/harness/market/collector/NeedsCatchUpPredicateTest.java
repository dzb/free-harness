package com.jujin.harness.market.collector;
import com.jujin.harness.market.collector.DataCollector;

import java.time.LocalDate;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 启动补采谓词（-Dfreeway.data.catchupOnStart 关闭后的纯逻辑面）。 */
class NeedsCatchUpPredicateTest {

    @Test
    void triggersWhenLaggingOrEmpty() {
        assertTrue(DataCollector.needsCatchUp(Optional.empty(), 0), "空库");
        assertTrue(DataCollector.needsCatchUp(
            Optional.of(LocalDate.of(2026, 9, 18)), 5169),
            "max 日期达标但 5169 只滞后仍须补采(实机场景: 少数新码掩盖大盘子)");
    }

    @Test
    void quietWhenAligned() {
        assertFalse(DataCollector.needsCatchUp(
            Optional.of(LocalDate.of(2026, 9, 18)), 0));
    }

    @Test
    void forcePassCappedToOncePerDay() {
        var today = LocalDate.of(2026, 9, 19);
        assertTrue(DataCollector.shouldSkipForcePass(today, today), "同日不再 force 轮");
        assertTrue(DataCollector.shouldSkipForcePass(today.plusDays(1), today), "防御时钟回拨");
        assertFalse(DataCollector.shouldSkipForcePass(today.minusDays(1), today));
        assertFalse(DataCollector.shouldSkipForcePass(null, today), "从未跑过 → 允许");
    }
}
