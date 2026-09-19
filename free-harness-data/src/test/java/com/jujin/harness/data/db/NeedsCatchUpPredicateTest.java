package com.jujin.harness.data.db;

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
}
