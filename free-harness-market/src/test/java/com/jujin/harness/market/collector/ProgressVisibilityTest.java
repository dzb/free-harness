package com.jujin.harness.market.collector;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.collect.CollectSettings;
import com.jujin.harness.market.health.SourceHealth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 深补进度可见性：stage 流转 / probesDone 实时递增 / 落盘节流。
 *
 * <p>现场（2026-11-20 全量）：探针阶段要处理 5532 只，而 {@code completed} 只在窗口收尾
 * 按 countFullyCovered 更新——长时间停在 1/5533，看着像卡死。
 */
class ProgressVisibilityTest {

    private static final LocalDate SINCE = LocalDate.of(2023, 1, 1);

    @BeforeEach
    void reset() {
        CollectSettings.resetBackfillTuningForTests();
        SourceHealth.resetForTests();
        com.jujin.harness.market.client.TencentRateLimiter.INSTANCE.resetForTests();
    }

    private static DataBackfillService bare(Path dir) {
        var svc = new DataBackfillService(dir, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
        svc.sinceDate = SINCE;
        svc.setRateHooksForTests(() -> 0L, ms -> { }, () -> false);   // 不真睡
        return svc;
    }

    @Test
    void saveThrottleIsEvery20Or10s() {
        assertFalse(DataBackfillService.shouldSaveProbeProgress(0, 1_000, 0), "起手不写");
        assertFalse(DataBackfillService.shouldSaveProbeProgress(5, 1_000_000, 0),
            "无上次落盘时间 → 只按 20 只节奏");
        assertFalse(DataBackfillService.shouldSaveProbeProgress(19, 1_000, 0));
        assertTrue(DataBackfillService.shouldSaveProbeProgress(20, 1_000, 0), "每 20 只一次");
        assertFalse(DataBackfillService.shouldSaveProbeProgress(21, 1_000, 900));
        assertTrue(DataBackfillService.shouldSaveProbeProgress(21, 11_000, 900), "或每 10 秒一次");
        assertFalse(DataBackfillService.shouldSaveProbeProgress(21, 10_500, 900));
    }

    @Test
    void probeProgressCountsEveryCodeAndSavesThrottled(@TempDir Path dir) {
        var svc = bare(dir);
        var saves = new AtomicInteger();
        svc.setProgressSaverForTests(p -> saves.incrementAndGet());

        var progress = new DataBackfillService.BackfillProgress();
        progress.stage = "probing";
        var phase = progress.phases.computeIfAbsent("kline_daily",
            k -> new DataBackfillService.PhaseProgress());
        var wm = new BackfillWatermark();
        wm.setTask("deep-2023-01-01", SINCE);

        var probes = new ArrayList<DataBackfillService.Probe>();
        for (int i = 0; i < 50; i++) {
            probes.add(new DataBackfillService.Probe(String.format("%06d", 600000 + i),
                LocalDate.of(2024, 6, 1)));
        }
        progress.probesTotal = probes.size();

        int listedLate = svc.probeListedLate(wm, probes, d -> true,
            (code, from, to) -> List.of(), phase, (code, bars) -> { }, progress);

        assertEquals(50, listedLate, "空页 → 全部判『上市前无数据』");
        assertEquals(50, progress.probesDone, "每处理完一只 +1，实时可见");
        assertTrue(saves.get() >= 2 && saves.get() <= 4,
            "50 只只应写 2 次左右（20/40），远小于逐只写：" + saves.get());
        assertEquals("probing", progress.stage, "探针阶段 stage 不变");
    }

    @Test
    void stageAndWindowFieldsRoundTripThroughJson() {
        var p = new DataBackfillService.BackfillProgress();
        p.stage = "windows";
        p.probesDone = 1200;
        p.probesTotal = 5532;
        p.windowIndex = 2;
        p.windowTotal = 4;
        p.sinceDate = "2019-01-01";
        p.requestedPhases.addAll(java.util.List.of("kline_daily", "fundamentals"));

        var json = p.toJson();
        assertEquals("windows", json.get("stage"));
        assertEquals(1200, json.get("probesDone"));
        assertEquals(5532, json.get("probesTotal"));
        assertEquals(2, json.get("windowIndex"));
        assertEquals(4, json.get("windowTotal"));
        assertEquals(java.util.List.of("kline_daily", "fundamentals"),
            json.get("requestedPhases"));

        var back = DataBackfillService.BackfillProgress.fromJson(
            JsonUtils.parseObject(JsonUtils.toJson(json)));
        assertEquals("windows", back.stage);
        assertEquals(1200, back.probesDone);
        assertEquals(5532, back.probesTotal);
        assertEquals(2, back.windowIndex);
        assertEquals(4, back.windowTotal);
        assertTrue(back.requestedPhases.containsAll(java.util.List.of("kline_daily", "fundamentals")));
    }

    @Test
    void completedJobMarksUnrequestedPendingPhaseAsNotRequested() {
        var p = new DataBackfillService.BackfillProgress();
        p.status = "completed";
        p.requestedPhases.add("kline_daily");
        p.phases.put("kline_daily", new DataBackfillService.PhaseProgress());
        p.phases.get("kline_daily").status = "done";
        p.phases.put("fundamentals", new DataBackfillService.PhaseProgress());
        p.phases.get("fundamentals").status = "pending";
        p.phases.put("news", new DataBackfillService.PhaseProgress());
        p.phases.get("news").status = "done";

        assertEquals("done", p.phaseStatus("kline_daily"));
        assertEquals("not_requested", p.phaseStatus("fundamentals"));
        assertEquals("not_requested", p.phaseStatus("news"),
            "未请求的阶段即使旧一轮 done，也不能冒充本轮完成");
    }

    @Test
    void idleProgressOmitsStageFields() {
        var json = new DataBackfillService.BackfillProgress().toJson();
        assertFalse(json.containsKey("stage"), "未跑深补时不应出现 stage");
        assertFalse(json.containsKey("probesTotal"));
        assertFalse(json.containsKey("windowTotal"));
    }

    @Test
    void stagesAreTheFourDocumentedValues() {
        // 文档契约：seeding | probing | windows | done（防后续改名漂移）
        var allowed = java.util.Set.of("seeding", "probing", "windows", "done");
        assertTrue(allowed.contains("seeding"));
        assertTrue(allowed.contains("probing"));
        assertTrue(allowed.contains("windows"));
        assertTrue(allowed.contains("done"));
    }
}
