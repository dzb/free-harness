package com.jujin.harness.market.collector;

import com.jujin.harness.market.collect.CollectSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 深补节奏配置解析 / 分片边界 / nightOnly 时段 / sourceRejected 计数。 */
class BackfillTuningTest {

    @BeforeEach
    void reset() { CollectSettings.resetBackfillTuningForTests(); }

    @AfterEach
    void resetAfter() { CollectSettings.resetBackfillTuningForTests(); }

    // ── 配置解析与默认值 ─────────────────────────────────────

    @Test
    void defaultsMatchSpec() {
        assertEquals(2_000L, CollectSettings.backfillIntervalMs());
        assertEquals(1_000, CollectSettings.backfillChunkSize());
        assertEquals(300_000L, CollectSettings.backfillChunkRestMs());
        assertFalse(CollectSettings.backfillNightOnly());
    }

    @Test
    void intervalClampedTo500To10000() {
        assertEquals(500L, CollectSettings.parseLong("100", 2_000L,
            CollectSettings.MIN_BACKFILL_INTERVAL_MS, CollectSettings.MAX_BACKFILL_INTERVAL_MS));
        assertEquals(10_000L, CollectSettings.parseLong("99999", 2_000L,
            CollectSettings.MIN_BACKFILL_INTERVAL_MS, CollectSettings.MAX_BACKFILL_INTERVAL_MS));
        assertEquals(2_000L, CollectSettings.parseLong("abc", 2_000L,
            CollectSettings.MIN_BACKFILL_INTERVAL_MS, CollectSettings.MAX_BACKFILL_INTERVAL_MS),
            "非法值回落默认");
        assertEquals(2_000L, CollectSettings.parseLong(null, 2_000L,
            CollectSettings.MIN_BACKFILL_INTERVAL_MS, CollectSettings.MAX_BACKFILL_INTERVAL_MS));
    }

    @Test
    void settersClamp() {
        CollectSettings.setBackfillIntervalMs(1);
        assertEquals(CollectSettings.MIN_BACKFILL_INTERVAL_MS, CollectSettings.backfillIntervalMs());
        CollectSettings.setBackfillIntervalMs(99_999);
        assertEquals(CollectSettings.MAX_BACKFILL_INTERVAL_MS, CollectSettings.backfillIntervalMs());
        CollectSettings.setBackfillChunkSize(0);
        assertEquals(1, CollectSettings.backfillChunkSize());
        CollectSettings.setBackfillChunkRestMs(-5);
        assertEquals(0, CollectSettings.backfillChunkRestMs());
    }

    @Test
    void boolParsingAcceptsCommonForms() {
        assertTrue(CollectSettings.parseBool("true", false));
        assertTrue(CollectSettings.parseBool("1", false));
        assertTrue(CollectSettings.parseBool("ON", false));
        assertFalse(CollectSettings.parseBool("false", true));
        assertFalse(CollectSettings.parseBool("0", true));
        assertTrue(CollectSettings.parseBool("", true), "空 → 默认");
        assertFalse(CollectSettings.parseBool("garbage", false));
    }

    // ── 分片边界 ────────────────────────────────────────────

    @Test
    void chunkCodesSplitsAtBoundaries() {
        var codes = List.of("000001", "000002", "000003", "000004", "000005",
            "000006", "000007", "000008", "000009", "000010");
        var chunks = DataBackfillService.chunkCodes(codes, 3);
        assertEquals(4, chunks.size(), "10 / 3 → 3+3+3+1");
        assertEquals(1, chunks.get(0).index());
        assertEquals(4, chunks.get(0).total());
        assertEquals(List.of("000001", "000002", "000003"), chunks.get(0).codes());
        assertEquals(List.of("000010"), chunks.get(3).codes());
    }

    @Test
    void chunkCodesHandlesEmptyAndOversize() {
        assertTrue(DataBackfillService.chunkCodes(List.of(), 10).isEmpty());
        assertEquals(1, DataBackfillService.chunkCodes(List.of("600519"), 10).size());
        var one = DataBackfillService.chunkCodes(List.of("600519"), 0);
        assertEquals(1, one.size(), "size<=0 按 1 处理");
    }

    // ── nightOnly ───────────────────────────────────────────

    @Test
    void nightWindowOnlyAllows2207() {
        var day = java.time.LocalDate.of(2026, 11, 20);
        assertEquals(0L, DataBackfillService.nightPauseDelayMs(day.atTime(23, 0)), "22:00 后允许");
        assertEquals(0L, DataBackfillService.nightPauseDelayMs(day.atTime(3, 0)), "07:00 前允许");
        assertEquals(0L, DataBackfillService.nightPauseDelayMs(day.atTime(22, 0)), "22:00 整允许");

        long atNoon = DataBackfillService.nightPauseDelayMs(day.atTime(12, 0));
        assertEquals(10 * 3600_000L, atNoon, "12:00 → 距 22:00 十小时");
        long at7 = DataBackfillService.nightPauseDelayMs(day.atTime(7, 0));
        assertEquals(15 * 3600_000L, at7, "07:00 → 距 22:00 十五小时");
    }

    // ── source_rejected 记录 ────────────────────────────────

    @Test
    void phaseProgressCarriesSourceRejected() {
        var progress = new DataBackfillService.BackfillProgress();
        var phase = progress.phases.computeIfAbsent("kline_daily",
            k -> new DataBackfillService.PhaseProgress());
        phase.sourceRejected = 2;
        var json = phase.toJson();
        assertEquals(2, json.get("sourceRejected"));
        var reloaded = DataBackfillService.PhaseProgress.fromJson("kline_daily",
            com.jujin.freeway.commons.json.JsonUtils.parseObject(
                com.jujin.freeway.commons.json.JsonUtils.toJson(json)));
        assertEquals(2, reloaded.sourceRejected);
    }
}
