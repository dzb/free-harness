package com.jujin.harness.market.collector;

import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第二锚点新鲜度守卫：判据是"是否已到最近收盘交易日"，不是"3 天窗口"。
 *
 * <p>2026-11-21 事故：缺 11-20 的 1618 只最新日期就是 11-19（3 天内），旧判据把它们
 * 一律当 fresh → 腾讯一挂就永远不走新浪兜底，缺口只能等源恢复。
 */
class SinaFallbackFreshnessTest {

    private static final LocalDate LAST_TRADING_DAY = LocalDate.of(2026, 11, 20);

    @Test
    void atLastTradingDayIsFreshAndSkipped() {
        assertTrue(DataCollector.sinaFallbackFresh(Optional.of(LAST_TRADING_DAY), LAST_TRADING_DAY),
            "已到最近收盘交易日 → 跳过第二锚点");
    }

    @Test
    void previousTradingDayIsNotFresh() {
        assertFalse(DataCollector.sinaFallbackFresh(
                Optional.of(LAST_TRADING_DAY.minusDays(1)), LAST_TRADING_DAY),
            "缺最近交易日一根 → 允许走新浪第二锚点");
    }

    @Test
    void muchOlderIsNotFresh() {
        assertFalse(DataCollector.sinaFallbackFresh(
                Optional.of(LAST_TRADING_DAY.minusDays(10)), LAST_TRADING_DAY),
            "更早 → 允许补齐");
    }

    @Test
    void missingLatestIsNotFresh() {
        assertFalse(DataCollector.sinaFallbackFresh(Optional.empty(), LAST_TRADING_DAY),
            "库内无数据 → 交给 Baidu 老路径，不算 fresh");
    }

    // ── 阈值：最近"已收盘"交易日（交易日 15:00 前回退到前一交易日）──

    @Test
    void tradingDayBeforeCloseUsesPreviousTradingDay() {
        // 2026-11-20（周五）是交易日；14:59 尚未收盘 → 今天的日线不算已完成
        assertEquals(LocalDate.of(2026, 11, 19),
            DataCollector.lastClosedTradingDay(
                java.time.LocalDateTime.of(2026, 11, 20, 14, 59), Market.CN),
            "盘中阈值取前一交易日");

        // 同一时刻：只缺 11-20 的票（最新 11-19）→ 不早于阈值 → 仍算 fresh，不白跑新浪
        assertTrue(DataCollector.sinaFallbackFresh(Optional.of(LocalDate.of(2026, 11, 19)),
            DataCollector.lastClosedTradingDay(
                java.time.LocalDateTime.of(2026, 11, 20, 14, 59), Market.CN)));
    }

    @Test
    void tradingDayAfterCloseUsesSameDay() {
        // 15:01 已收盘 → 阈值就是当天
        assertEquals(LocalDate.of(2026, 11, 20),
            DataCollector.lastClosedTradingDay(
                java.time.LocalDateTime.of(2026, 11, 20, 15, 1), Market.CN),
            "收盘后阈值取当天");
        assertEquals(LocalDate.of(2026, 11, 20),
            DataCollector.lastClosedTradingDay(
                java.time.LocalDateTime.of(2026, 11, 20, 15, 0), Market.CN),
            "15:00 整视为已收盘（边界含）");
    }
}
