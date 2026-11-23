package com.jujin.harness.market.collector;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 水位线"一个交易日"容差（2026-11-21 现场：since=2019-01-01 是元旦，实际最早数据
 * 2019-01-02，旧判定把它当没覆盖 → 每次重启把已补 2897 只重做）。
 */
class WatermarkToleranceTest {

    private static final LocalDate SINCE = LocalDate.of(2019, 1, 1);

    @Test
    void firstTradingDayAfterSinceCountsAsCovered() {
        assertTrue(BackfillWatermark.covers(LocalDate.of(2019, 1, 2), SINCE),
            "2019-01-02 是 2019-01-01 之后的首个交易日 → 视为覆盖");
        assertFalse(BackfillWatermark.covers(LocalDate.of(2019, 1, 3), SINCE),
            "第二个交易日不算（中间那段没补）");
    }

    @Test
    void directCoverageStillWorks() {
        assertTrue(BackfillWatermark.covers(SINCE, SINCE));
        assertTrue(BackfillWatermark.covers(LocalDate.of(2018, 6, 1), SINCE));
        assertFalse(BackfillWatermark.covers(LocalDate.of(2019, 6, 1), SINCE));
        assertFalse(BackfillWatermark.covers(null, SINCE));
    }

    @Test
    void weekendAndHolidayBoundaries() {
        // target 是国庆首日（休市）：节后首个交易日 2019-10-08 算覆盖
        LocalDate oct1 = LocalDate.of(2019, 10, 1);
        assertFalse(com.jujin.harness.market.TradingCalendar.isTradingDay(
            oct1, com.jujin.harness.market.Market.CN), "2019-10-01 应识别为休市");
        assertTrue(BackfillWatermark.covers(LocalDate.of(2019, 10, 8), oct1));
        assertFalse(BackfillWatermark.covers(LocalDate.of(2019, 10, 9), oct1));
        // target 是周六：下周一算首个交易日
        LocalDate sat = LocalDate.of(2020, 1, 4);
        assertTrue(BackfillWatermark.covers(LocalDate.of(2020, 1, 6), sat));
        assertFalse(BackfillWatermark.covers(LocalDate.of(2020, 1, 7), sat));
        // target 本身是交易日：次日才有数据 = 真缺口（缺的就是那天）
        assertFalse(BackfillWatermark.covers(LocalDate.of(2020, 1, 1), LocalDate.of(2019, 12, 31)));
    }

    @Test
    void coversToIsIdempotentOnExistingFiles() {
        var wm = new BackfillWatermark();
        wm.setTask("deep-2019-01-01", SINCE);
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "600519", LocalDate.of(2019, 1, 2));

        assertTrue(wm.coversTo(BackfillWatermark.TOPIC_KLINE, "600519", SINCE),
            "历史文件里的 2019-01-02 不改写也能识别为已覆盖");
        assertTrue(wm.coversTo(BackfillWatermark.TOPIC_KLINE, "600519", SINCE));
        assertEquals(LocalDate.of(2019, 1, 2),
            wm.coveredTo(BackfillWatermark.TOPIC_KLINE, "600519").orElseThrow(),
            "判定幂等，且不修改已存值");
    }

    @Test
    void seedValueHasSameTolerance() {
        assertEquals(SINCE, DataBackfillService.seedValue(LocalDate.of(2019, 1, 2), SINCE),
            "earliest = since 之后首个交易日 → 播到 since");
        assertEquals(LocalDate.of(2019, 1, 3),
            DataBackfillService.seedValue(LocalDate.of(2019, 1, 3), SINCE),
            "更晚的起点是真缺口，保持原值");
        assertEquals(SINCE, DataBackfillService.seedValue(SINCE, SINCE));
        assertEquals(SINCE, DataBackfillService.seedValue(LocalDate.of(2018, 1, 2), SINCE),
            "起点早于 since → 播到 since");
        // 幂等：重复播种值不变
        var once = DataBackfillService.seedValue(LocalDate.of(2019, 1, 2), SINCE);
        assertEquals(once, DataBackfillService.seedValue(once, SINCE));
        // 假期边界（since 是国庆首日，休市；10-08 是节后首个交易日 → 播到 since）
        assertEquals(LocalDate.of(2019, 10, 1),
            DataBackfillService.seedValue(LocalDate.of(2019, 10, 8), LocalDate.of(2019, 10, 1)));
        // since 是交易日 → 节后才有数据是真缺口
        assertEquals(LocalDate.of(2019, 10, 8),
            DataBackfillService.seedValue(LocalDate.of(2019, 10, 8), LocalDate.of(2019, 9, 30)));
        // since 本身是交易日：次日才有数据 = 真缺口，不做容差
        LocalDate tradingSince = LocalDate.of(2020, 1, 2);
        assertTrue(com.jujin.harness.market.TradingCalendar.isTradingDay(
            tradingSince, com.jujin.harness.market.Market.CN));
        assertEquals(LocalDate.of(2020, 1, 3),
            DataBackfillService.seedValue(LocalDate.of(2020, 1, 3), tradingSince));
    }
}
