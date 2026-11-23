package com.jujin.harness.market.service;

import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.market.cache.SectorCache.SectorDay;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SectorRSService 单位衔接回归钉（2026-11-23）：板块快照存百分比，
 * 但 RS 加速度要与"基准指数/ K 线推导"的小数收益率相减，进计算前必须 /100。
 */
class SectorRSUnitConversionTest {

    @Test
    void sectorDayPercentIsConvertedToFraction() {
        var days = new ArrayList<>(List.of(
            new SectorDay(LocalDate.of(2026, 11, 20), List.of(
                new SectorCache.SectorEntry("半导体", 7.74, 42, "600001"))),
            new SectorDay(LocalDate.of(2026, 11, 21), List.of(
                new SectorCache.SectorEntry("半导体", -1.25, 40, "")))));

        var data = SectorRSService.buildDailyChangesFromSectorDays(days);

        assertEquals(0.0774, data.dailyChanges().get(0).get("半导体"), 1e-9,
            "7.74% 进 RS 计算前要变成 0.0774，与 benchChanges 同单位");
        assertEquals(-0.0125, data.dailyChanges().get(1).get("半导体"), 1e-9);
        assertEquals(List.of(LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 21)),
            data.tradingDays(), "按日期升序");
    }
}
