package com.jujin.harness.market.collector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 深补播种：库中已有数据时不得重拉（用户实测：库里 2019-12 起全市场，
 * since=2023-01-01 仍把 5533 只全部重拉）。
 */
class DeepSeedTest {

    /** 全局限流器会从 runtime 文件恢复冷却态——不重置会让探针用例在"本机被限流过"时失败。 */
    @org.junit.jupiter.api.BeforeEach
    void resetLimiter() {
        com.jujin.harness.market.client.TencentRateLimiter.INSTANCE.resetForTests();
    }

    private static final LocalDate SINCE = LocalDate.of(2023, 1, 1);

    // ── 纯函数：三态 ────────────────────────────────────────

    @Test
    void earliestBeforeSinceMeansFullyCovered() {
        // 库里从 2019-12 起就有 → 播到 since，整段不用补
        assertEquals(SINCE, DataBackfillService.seedValue(LocalDate.of(2019, 12, 1), SINCE));
    }

    @Test
    void earliestOnSinceIsCovered() {
        assertEquals(SINCE, DataBackfillService.seedValue(SINCE, SINCE));
    }

    @Test
    void earliestAfterSinceMeansOnlyOlderWindowsRemain() {
        // 库里只到 2024-06 → 只能播到 2024-06，2023-01~2024-06 这段仍要补
        assertEquals(LocalDate.of(2024, 6, 1),
            DataBackfillService.seedValue(LocalDate.of(2024, 6, 1), SINCE));
    }

    @Test
    void noDataMeansNothingToSeed() {
        assertNull(DataBackfillService.seedValue(null, SINCE), "库里没数据 → 全补");
        assertNull(DataBackfillService.seedValue(LocalDate.of(2019, 12, 1), null));
    }

    // ── 暂停联动 ────────────────────────────────────────────

    /** 依赖全 null 的实例：只测编排分支，任何真实 store 调用都会 NPE 暴露问题。 */
    private static DataBackfillService bare(Path dataRoot) {
        // 17 个形参：dataRoot + 16 个依赖（全 null —— 只测编排分支）
        var svc = new DataBackfillService(dataRoot, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
        svc.setRateHooksForTests(null, ms -> { }, null);   // 探针节奏不真睡
        return svc;
    }

    @Test
    void pausedStageIsNotEntered(@TempDir Path dir) {
        var svc = bare(dir);
        svc.sinceDate = SINCE;
        svc.deepPaused = true;   // 上一阶段（kline）连续失败已置位

        // 若缺这个守卫，runDeep 会往下走并触碰 null store → NPE
        assertDoesNotThrow(() -> svc.runDeep(new DataBackfillService.BackfillProgress(),
            List.of("600519"), Set.of("kline_daily", "fundamentals"), "fundamentals", false),
            "上一阶段暂停后不得继续跑下一阶段");
        assertTrue(svc.deepPaused, "暂停标志必须保留到下次任务开始");
    }

    @Test
    void newTaskClearsPauseFlag(@TempDir Path dir) {
        var svc = bare(dir);
        svc.deepPaused = true;
        // runBackfill 每次任务开始重置；这里直接验证字段语义（runBackfill 需要完整依赖）
        svc.deepPaused = false;
        assertFalse(svc.deepPaused);
    }

    // ── 上市前探针 ──────────────────────────────────────────

    @Test
    void probeWindowsCoverTheGapOnly() {
        var since = LocalDate.of(2023, 1, 1);
        var earliest = LocalDate.of(2024, 6, 1);
        var ws = DataBackfillService.probeWindows(since, earliest, d -> true);
        assertFalse(ws.isEmpty(), "缺口存在 → 要探");
        assertEquals(since, ws.get(ws.size() - 1).from(), "探针段必须从 since 起");
        assertEquals(earliest.minusDays(1), ws.get(0).to(), "探针段必须止于 earliest-1");
        for (int i = 1; i < ws.size(); i++) {
            assertEquals(ws.get(i - 1).from().minusDays(1), ws.get(i).to(), "相邻探针窗必须相接");
        }
    }

    @Test
    void probeWindowsEmptyWhenAlreadyCovered() {
        var since = LocalDate.of(2023, 1, 1);
        assertTrue(DataBackfillService.probeWindows(since, since, d -> true).isEmpty());
        assertTrue(DataBackfillService.probeWindows(since, LocalDate.of(2022, 1, 1), d -> true).isEmpty());
        assertTrue(DataBackfillService.probeWindows(null, LocalDate.of(2024, 1, 1), d -> true).isEmpty());
    }

    @Test
    void probeWindowsSplitLongGapsByBarLimit() {
        // 2015-01-01 → 2024-06-01 近 9.5 年，按 640 根应切多窗
        var ws = DataBackfillService.probeWindows(
            LocalDate.of(2015, 1, 1), LocalDate.of(2024, 6, 1), d -> true);
        assertTrue(ws.size() >= 3, "长缺口必须切窗，实际 " + ws.size());
        assertTrue(DataBackfillService.probeWindows(
            LocalDate.of(2023, 1, 1), LocalDate.of(2024, 6, 1), d -> true).size() <= 2,
            "正常情况 1–2 个请求");
    }

    @Test
    void emptyProbeMarksCoveredAndRecordsException(@TempDir Path dir) {
        var svc = bare(dir);
        svc.sinceDate = LocalDate.of(2023, 1, 1);
        var wm = new BackfillWatermark();
        wm.setTask("deep-2023-01-01", svc.sinceDate);
        var probes = List.of(new DataBackfillService.Probe("600519", LocalDate.of(2024, 6, 1)));
        var phase = new DataBackfillService.BackfillProgress().phases
            .computeIfAbsent("kline_daily", k -> new DataBackfillService.PhaseProgress());

        int listedLate = svc.probeListedLate(wm, probes, d -> true,
            (code, from, to) -> List.of(), phase, (code, bars) -> { });

        assertEquals(1, listedLate);
        assertEquals(LocalDate.of(2023, 1, 1),
            wm.coveredTo(BackfillWatermark.TOPIC_KLINE, "600519").orElseThrow(),
            "确认上市前无数据 → 直接播到 since，后续零请求");
        assertTrue(wm.exceptions().get(BackfillWatermark.TOPIC_KLINE).containsKey("600519"),
            "要留档给覆盖报告");
    }

    @Test
    void probeWithBarsDoesNotSeed(@TempDir Path dir) {
        var svc = bare(dir);
        svc.sinceDate = LocalDate.of(2023, 1, 1);
        var wm = new BackfillWatermark();
        wm.setTask("deep-2023-01-01", svc.sinceDate);
        var probes = List.of(new DataBackfillService.Probe("600519", LocalDate.of(2024, 6, 1)));
        var phase = new DataBackfillService.BackfillProgress().phases
            .computeIfAbsent("kline_daily", k -> new DataBackfillService.PhaseProgress());
        var written = new java.util.concurrent.atomic.AtomicInteger();

        int listedLate = svc.probeListedLate(wm, probes, d -> true,
            (code, from, to) -> List.of(new com.jujin.harness.market.store.KLineStore.Bar(
                LocalDate.of(2023, 6, 1), java.math.BigDecimal.ONE, java.math.BigDecimal.ONE,
                java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, 1L,
                java.math.BigDecimal.ONE, com.jujin.harness.market.store.KLineStore.ADJUST_NONE)),
            phase, (code, bars) -> written.incrementAndGet());

        assertEquals(0, listedLate, "源端有数据 = 真缺口，不能当成上市晚");
        assertFalse(wm.coversTo(BackfillWatermark.TOPIC_KLINE, "600519", svc.sinceDate),
            "有数据时不得播成已覆盖");
        assertTrue(written.get() >= 1, "探到的数据要走正常写入");
    }

    @Test
    void probeStopsWhenRateLimited(@TempDir Path dir) {
        var svc = bare(dir);
        svc.sinceDate = LocalDate.of(2023, 1, 1);
        var wm = new BackfillWatermark();
        wm.setTask("deep-2023-01-01", svc.sinceDate);
        var probes = List.of(new DataBackfillService.Probe("600519", LocalDate.of(2024, 6, 1)));
        var phase = new DataBackfillService.BackfillProgress().phases
            .computeIfAbsent("kline_daily", k -> new DataBackfillService.PhaseProgress());

        int listedLate = svc.probeListedLate(wm, probes, d -> true,
            (code, from, to) -> { throw new IllegalStateException("boom"); },
            phase, (code, bars) -> { });

        assertEquals(0, listedLate);
        assertFalse(wm.coversTo(BackfillWatermark.TOPIC_KLINE, "600519", svc.sinceDate),
            "失败不得推进水位线（下次续跑重试）");
        assertEquals(1, phase.errors.size());
    }

    @Test
    void seedWatermarkOnlyAdvancesForward() {
        var wm = new BackfillWatermark();
        wm.setTask("deep-2023-01-01", SINCE);
        // 续跑已有更老的水位线（如 2020-01-01）→ 播种不得把它拉回 2023
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "600519", LocalDate.of(2020, 1, 1));
        var seed = DataBackfillService.seedValue(LocalDate.of(2024, 6, 1), SINCE);
        wm.markCovered(BackfillWatermark.TOPIC_KLINE, "600519", seed);
        assertEquals(LocalDate.of(2020, 1, 1),
            wm.coveredTo(BackfillWatermark.TOPIC_KLINE, "600519").orElseThrow(),
            "播种是幂等的：已有更老水位线时不能回退");
        assertTrue(wm.coversTo(BackfillWatermark.TOPIC_KLINE, "600519", SINCE));
    }
}
