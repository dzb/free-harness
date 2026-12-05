package com.jujin.harness.diagnosis.experience;

import com.jujin.harness.market.store.InvalidationLedger;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** ExperienceLoop 判定函数 — 矛盾阈值 / 价格条件语义 / 到期判定。 */
class ExperienceLoopTest {

    @Test
    void contradictionThresholds() {
        // 买入但亏损 → 矛盾；阈值内（±3%）不算
        assertTrue(ExperienceLoop.contradicts("BUY", -0.05));
        assertTrue(ExperienceLoop.contradicts("OVERWEIGHT", -0.03));
        assertFalse(ExperienceLoop.contradicts("BUY", -0.02), "阈值内不算显著矛盾");
        assertTrue(ExperienceLoop.contradicts("SELL", 0.04));
        assertTrue(ExperienceLoop.contradicts("UNDERWEIGHT", 0.03));
        assertFalse(ExperienceLoop.contradicts("SELL", -0.10), "卖出且亏损 = 方向正确");
        assertFalse(ExperienceLoop.contradicts("HOLD", 0.50), "HOLD 无方向语义");
        assertFalse(ExperienceLoop.contradicts(null, -0.50));
    }

    private static InvalidationLedger.Ticket ticket(String direction, String level, String due) {
        return new InvalidationLedger.Ticket(1L, "600519", "贵州茅台", "value", "BUY",
            80, "跌破 1500", "price", new BigDecimal(level), direction,
            "2026-11-01", due, "pending", null);
    }

    @Test
    void priceConditionBelowAndAbove() {
        // 缺省方向 = below（DiagnosisClosureService 同源语义）
        assertTrue(ExperienceLoop.priceConditionMet(ticket(null, "1500", "2026-12-01"), new BigDecimal("1499")));
        assertTrue(ExperienceLoop.priceConditionMet(ticket("below", "1500", "2026-12-01"), new BigDecimal("1500")));
        assertFalse(ExperienceLoop.priceConditionMet(ticket("below", "1500", "2026-12-01"), new BigDecimal("1501")));
        assertTrue(ExperienceLoop.priceConditionMet(ticket("above", "1800", "2026-12-01"), new BigDecimal("1800")));
        assertFalse(ExperienceLoop.priceConditionMet(ticket("above", "1800", "2026-12-01"), new BigDecimal("1799")));
    }

    @Test
    void percentStringIsNotDecisiveFiftyPercent() {
        assertEquals(-0.005, ExperienceLoop.parseReturn("-0.5%"), 1e-12);
        assertFalse(ExperienceLoop.contradicts("BUY", ExperienceLoop.parseReturn("-0.5%")),
            "-0.5% 不应跨过 3% 矛盾阈值");
        assertTrue(ExperienceLoop.contradicts("BUY", ExperienceLoop.parseReturn("-5%")));
    }

    @Test
    void dueDateSemantics() {
        LocalDate today = LocalDate.of(2026, 11, 11);
        assertTrue(ExperienceLoop.isDue(ticket("below", "1500", "2026-11-11"), today), "当天到期");
        assertTrue(ExperienceLoop.isDue(ticket("below", "1500", "2026-11-10"), today), "过期");
        assertFalse(ExperienceLoop.isDue(ticket("below", "1500", "2026-11-12"), today), "未到期");
        assertFalse(ExperienceLoop.isDue(ticket("below", "1500", null), today), "无期限不算到期");
        assertFalse(ExperienceLoop.isDue(ticket("below", "1500", "垃圾"), today), "坏数据 fail-soft");
    }
}
