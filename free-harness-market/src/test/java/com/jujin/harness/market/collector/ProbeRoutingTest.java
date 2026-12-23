package com.jujin.harness.market.collector;

import com.jujin.harness.market.collect.CollectSettings;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.client.SinaKLineClient;
import com.jujin.harness.market.health.SourceHealth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 探针路径的选源：腾讯封控时探针必须走东财，不能再被"腾讯封控即等待"的前置闸门挡住
 * （实测 12:39 全量：probe 在腾讯封控期连续退避，而同任务的窗口路径已能切东财）。
 */
class ProbeRoutingTest {

    private static final LocalDate SINCE = LocalDate.of(2023, 1, 1);

    @BeforeEach
    void reset() {
        CollectSettings.resetBackfillTuningForTests();
        CollectSettings.setBackfillIntervalMs(500);
        SourceHealth.resetForTests();
        TencentReset.reset();
    }

    private static DataBackfillService bare(Path dir, AtomicBoolean blocked, List<Long> sleeps) {
        var svc = new DataBackfillService(dir, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
        svc.sinceDate = SINCE;
        svc.setRateHooksForTests(() -> 0L, sleeps::add, blocked::get);
        return svc;
    }

    private static BackfillWatermark watermark() {
        var wm = new BackfillWatermark();
        wm.setTask("deep-2023-01-01", SINCE);
        return wm;
    }

    @Test
    void blockedTencentProbeGoesToEastmoneyAndEmptyIsNotRateLimited(@TempDir Path dir) {
        var blocked = new AtomicBoolean(true);          // 腾讯封控中
        var sleeps = new ArrayList<Long>();
        var svc = bare(dir, blocked, sleeps);
        var tencentCalls = new AtomicInteger();
        var eastmoneyCalls = new AtomicInteger();
        svc.setFetchersForTests(
            (code, from, to) -> { tencentCalls.incrementAndGet(); return List.of(); },
            (code, from, to) -> { eastmoneyCalls.incrementAndGet(); return List.of(); });

        var wm = watermark();
        var phase = new DataBackfillService.BackfillProgress().phases
            .computeIfAbsent("kline_daily", k -> new DataBackfillService.PhaseProgress());
        var probes = List.of(new DataBackfillService.Probe("600000", LocalDate.of(2024, 6, 1)));

        int listedLate = svc.probeListedLate(wm, probes, d -> true, svc::fetchDeepBars,
            phase, (code, bars) -> { });

        assertEquals(1, listedLate, "东财空页 = 真实的『上市前无数据』，正常播覆盖");
        assertEquals(0, tencentCalls.get(), "腾讯封控期间探针不得发腾讯请求");
        assertEquals(1, eastmoneyCalls.get(), "探针必须直接走东财");
        assertEquals(0, svc.rateLimitWaits(), "东财空页不算限流，不得进入退避等待");
        assertTrue(sleeps.stream().noneMatch(ms -> ms > 30_000L), "不得出现冷却退避: " + sleeps);
        assertTrue(wm.coveredTo(BackfillWatermark.TOPIC_KLINE, "600000").orElseThrow()
            .equals(SINCE), "确认无数据 → 播到 since");
        assertEquals(0, phase.errors.size());
    }

    @Test
    void usableTencentKeepsProbeOnTencent(@TempDir Path dir) {
        var blocked = new AtomicBoolean(false);         // 腾讯可用
        var sleeps = new ArrayList<Long>();
        var svc = bare(dir, blocked, sleeps);
        var tencentCalls = new AtomicInteger();
        var eastmoneyCalls = new AtomicInteger();
        KLineBar bar = new SinaKLineClient.SinaBar(LocalDate.of(2024, 5, 31),
            new BigDecimal("10"), new BigDecimal("11"), new BigDecimal("9"),
            new BigDecimal("10.5"), 1000);
        svc.setFetchersForTests(
            (code, from, to) -> { tencentCalls.incrementAndGet(); return List.of(bar); },
            (code, from, to) -> { eastmoneyCalls.incrementAndGet(); return List.of(); });

        var wm = watermark();
        var phase = new DataBackfillService.BackfillProgress().phases
            .computeIfAbsent("kline_daily", k -> new DataBackfillService.PhaseProgress());
        var probes = List.of(new DataBackfillService.Probe("600000", LocalDate.of(2024, 6, 1)));

        int listedLate = svc.probeListedLate(wm, probes, d -> true, svc::fetchDeepBars,
            phase, (code, bars) -> { });

        assertEquals(0, listedLate, "有数据 → 不是『上市前无数据』");
        assertEquals(1, tencentCalls.get(), "腾讯可用时行为不变");
        assertEquals(0, eastmoneyCalls.get());
        assertEquals("tencent", svc.currentSource());
    }

    @Test
    void tencentEmptyWhileBlockedIsStillRateLimited(@TempDir Path dir) {
        var blocked = new AtomicBoolean(false);
        var svc = bare(dir, blocked, new ArrayList<>());
        // 请求期间被风控：空页 + 封控置位 → 必须按限流重试（不能当"源端无此段"）
        svc.setFetchersForTests((code, from, to) -> {
            blocked.set(true);
            return List.of();
        }, (code, from, to) -> List.of());

        var e = assertThrows(DataBackfillService.RateLimitedException.class,
            () -> svc.fetchDeepBars("600000", LocalDate.of(2024, 1, 1), LocalDate.of(2024, 6, 1)));
        assertTrue(e.getMessage().contains("空页"), e.getMessage());
    }

    @Test
    void probePacingIsNotExtendedByTencentCooldown(@TempDir Path dir) {
        // 回归（2026-11-20 实测）：探针的每请求 pacing（apiDelayMs）误用冷却"延长"逻辑，
        // 腾讯被封时 500ms 被放大成 Tencent 剩余冷却（319s），probesDone 卡住不动。
        var blocked = new AtomicBoolean(true);
        var sleeps = new ArrayList<Long>();
        var svc = bare(dir, blocked, sleeps);
        svc.setRateHooksForTests(() -> 319_000L, sleeps::add, blocked::get);
        svc.setFetchersForTests(
            (code, from, to) -> List.of(),
            (code, from, to) -> List.of());

        var wm = watermark();
        var phase = new DataBackfillService.BackfillProgress().phases
            .computeIfAbsent("kline_daily", k -> new DataBackfillService.PhaseProgress());
        var progress = new DataBackfillService.BackfillProgress();
        progress.stage = "probing";
        progress.probesTotal = 1;

        svc.probeListedLate(wm,
            List.of(new DataBackfillService.Probe("600000", LocalDate.of(2024, 6, 1))),
            d -> true, svc::fetchDeepBars, phase, (code, bars) -> { }, progress);

        long total = sleeps.stream().mapToLong(Long::longValue).sum();
        assertTrue(total < 5_000,
            "pacing 不得被腾讯冷却放大（实际睡了 " + total + "ms）: " + sleeps);
        assertEquals(1, progress.probesDone);
    }

    /** 限流器全局状态在各用例间重置。 */
    static final class TencentReset {
        static void reset() {
            com.jujin.harness.market.client.TencentRateLimiter.INSTANCE.resetForTests();
        }
    }
}
