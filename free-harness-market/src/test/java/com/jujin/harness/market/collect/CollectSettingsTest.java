package com.jujin.harness.market.collect;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** 采集窗口口径：年初对齐（含跨年边界）、年数钳制、配置解析、地板判定。 */
class CollectSettingsTest {

    @AfterEach
    void resetFloor() {
        CollectSettings.setKlineEarliest(null);
    }

    // ── 年初对齐 ────────────────────────────────────────────

    @Test
    void yearAlignedStartsAtJanuaryFirst() {
        // 今天 2026-11-19 → 3 年 → 2023-01-01（不是 2023-11-19）
        assertEquals(LocalDate.of(2023, 1, 1),
            CollectSettings.yearAlignedSince(LocalDate.of(2026, 11, 19), 3));
        assertEquals(LocalDate.of(2025, 1, 1),
            CollectSettings.yearAlignedSince(LocalDate.of(2026, 11, 19), 1));
        assertEquals(LocalDate.of(2016, 1, 1),
            CollectSettings.yearAlignedSince(LocalDate.of(2026, 11, 19), 10));
    }

    @Test
    void yearAlignedIsStableWithinTheSameYear() {
        // 年内任一天都得到同一个起点——否则断点续跑/覆盖判定会抖
        LocalDate jan1 = CollectSettings.yearAlignedSince(LocalDate.of(2026, 1, 1), 3);
        LocalDate dec31 = CollectSettings.yearAlignedSince(LocalDate.of(2026, 12, 31), 3);
        assertEquals(jan1, dec31);
        assertEquals(LocalDate.of(2023, 1, 1), jan1);
    }

    @Test
    void yearAlignedAcrossYearBoundary() {
        // 跨年：12-31 → 次年 01-01，起点整体后移一年
        assertEquals(LocalDate.of(2022, 1, 1),
            CollectSettings.yearAlignedSince(LocalDate.of(2025, 12, 31), 3));
        assertEquals(LocalDate.of(2023, 1, 1),
            CollectSettings.yearAlignedSince(LocalDate.of(2026, 1, 1), 3));
        // 闰年不影响年初对齐
        assertEquals(LocalDate.of(2023, 1, 1),
            CollectSettings.yearAlignedSince(LocalDate.of(2024, 2, 29), 1));
    }

    // ── 年数钳制 / 配置解析 ──────────────────────────────────

    @Test
    void yearsAreClamped() {
        assertEquals(1, CollectSettings.clampYears(0));
        assertEquals(1, CollectSettings.clampYears(-5));
        assertEquals(10, CollectSettings.clampYears(11));
        assertEquals(3, CollectSettings.clampYears(3));
    }

    @Test
    void parseYearsFallsBackToDefault() {
        assertEquals(3, CollectSettings.parseYears(null));
        assertEquals(3, CollectSettings.parseYears("  "));
        assertEquals(3, CollectSettings.parseYears("abc"));
        assertEquals(5, CollectSettings.parseYears("5"));
        assertEquals(
            10, CollectSettings.parseYears("99"), "越界钳制到上限");
    }

    // ── 地板 ────────────────────────────────────────────────

    @Test
    void floorDefaultsTo2015() {
        assertEquals(LocalDate.of(2015, 1, 1), CollectSettings.klineEarliest());
        assertTrue(CollectSettings.beforeFloor(LocalDate.of(2014, 12, 31)));
        assertFalse(CollectSettings.beforeFloor(LocalDate.of(2015, 1, 1)), "地板当天不算早于地板");
        assertFalse(CollectSettings.beforeFloor(null), "未指定起点不触发地板");
    }

    @Test
    void floorIsConfigurableAndMessageExplains() {
        CollectSettings.setKlineEarliest(LocalDate.of(2020, 1, 1));
        assertTrue(CollectSettings.beforeFloor(LocalDate.of(2019, 6, 1)));
        assertFalse(CollectSettings.beforeFloor(LocalDate.of(2020, 1, 1)));

        String msg = CollectSettings.floorMessage(LocalDate.of(2019, 6, 1));
        assertTrue(msg.contains("2020-01-01"), "拒绝文案必须写明地板日期");
        assertTrue(msg.contains("2019-06-01"), "拒绝文案必须回显请求起点");
    }

    @Test
    void floorResetToDefaultOnNull() {
        CollectSettings.setKlineEarliest(LocalDate.of(2020, 1, 1));
        CollectSettings.setKlineEarliest(null);
        assertEquals(CollectSettings.DEFAULT_KLINE_EARLIEST, CollectSettings.klineEarliest());
    }
}
