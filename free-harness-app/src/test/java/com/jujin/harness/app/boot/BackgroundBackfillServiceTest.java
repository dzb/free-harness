package com.jujin.harness.app.boot;

import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 后台全量补数的配置与关闭语义（docs/first-run.md §6）。 */
class BackgroundBackfillServiceTest {

    private static SymbolSource symbols(Map<String, String> values) {
        return new SymbolSource() {
            @Override public String resolve(String name) { return values.get(name); }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) { return null; }
            @Override public String expand(String input) { return input; }
        };
    }

    private static BackgroundBackfillService service(SymbolSource symbols, Path stateFile) {
        return new BackgroundBackfillService(null, null, null, null, symbols, stateFile);
    }

    @Test
    void defaultsWhenUnconfigured(@TempDir Path dir) {
        var svc = service(null, dir.resolve("boot.json"));
        // 2026-11-19 零门禁：全市场后台补数默认关闭，只在用户显式要求时跑
        assertFalse(svc.enabled(), "bootstrap.background.enabled 默认 false");
        assertEquals(90, svc.delaySeconds());
        // 2026-11-19 统一窗口：深度跟随 collect.historyYears（默认 3），不再是 5
        assertEquals(3, svc.depthYears());
        assertEquals(15, svc.cooldownSeconds());
    }

    @Test
    void configOverridesAndClamps(@TempDir Path dir) {
        var svc = service(symbols(Map.of(
            BackgroundBackfillService.DELAY_KEY, "10",
            BackgroundBackfillService.DEPTH_KEY, "99",
            BackgroundBackfillService.COOLDOWN_KEY, "0")), dir.resolve("boot.json"));
        assertEquals(10, svc.delaySeconds());
        assertEquals(20, svc.depthYears(), "越界钳制到上限");
        assertEquals(1, svc.cooldownSeconds(), "越界钳制到下限");
    }

    @Test
    void disabledScheduleIsNoOp(@TempDir Path dir) {
        Path file = dir.resolve("boot.json");
        var svc = service(symbols(Map.of(BackgroundBackfillService.ENABLED_KEY, "false")), file);
        assertFalse(svc.enabled());
        svc.schedule();
        assertFalse(Files.exists(file), "关闭时不得写状态或起线程");
    }

    // ── 统一窗口：collect.historyYears + 年初对齐 ──────────

    @Test
    void depthYearsFollowsUnifiedWindow(@TempDir Path dir) {
        var svc = service(symbols(Map.of(
            com.jujin.harness.market.collect.CollectSettings.HISTORY_YEARS_KEY, "4")),
            dir.resolve("boot.json"));
        assertEquals(4, svc.depthYears(), "未显式配置 depthYears 时跟随 collect.historyYears");
    }

    @Test
    void explicitDepthStillWins(@TempDir Path dir) {
        var svc = service(symbols(Map.of(
            BackgroundBackfillService.DEPTH_KEY, "6",
            com.jujin.harness.market.collect.CollectSettings.HISTORY_YEARS_KEY, "4")),
            dir.resolve("boot.json"));
        assertEquals(6, svc.depthYears(), "显式 depthYears 压过统一窗口");
    }

    @Test
    void backgroundSinceIsYearAligned(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("boot.json");
        var state = new BootState();
        state.stage = "ready";
        state.save(file);

        var svc = service(symbols(Map.of(BackgroundBackfillService.DELAY_KEY, "3600",
            BackgroundBackfillService.ENABLED_KEY, "true")), file);
        svc.schedule();

        BootState reloaded = BootState.load(file);
        var since = java.time.LocalDate.parse(reloaded.backgroundSinceDate);
        assertEquals(1, since.getMonthValue(), "后台全量起点必须年初对齐: " + since);
        assertEquals(com.jujin.harness.market.TimeUtils.nowCn().getYear() - 3, since.getYear());
    }

    @Test
    void existingBackgroundSinceIsKept(@TempDir Path dir) throws Exception {
        // 同任务续跑不改口径：已有 backgroundSinceDate 原样保留
        Path file = dir.resolve("boot.json");
        var state = new BootState();
        state.stage = "ready";
        state.backgroundSinceDate = "2020-03-15";
        state.save(file);

        var svc = service(symbols(Map.of(BackgroundBackfillService.DELAY_KEY, "3600",
            BackgroundBackfillService.ENABLED_KEY, "true")), file);
        svc.schedule();
        assertEquals("2020-03-15", BootState.load(file).backgroundSinceDate);
    }

    // ── P1-B：残留 running/scheduled 必须能重新调度 ──────────

    @Test
    void staleRunningStageIsRescheduled(@TempDir Path dir) throws Exception {
        // 上个进程在后台补数中途被杀：文件停在 running，但没有活线程
        Path file = dir.resolve("boot.json");
        var state = new BootState();
        state.stage = "ready";
        state.backgroundStage = "running";
        state.backgroundSinceDate = "2021-11-19";
        state.save(file);

        var svc = service(symbols(Map.of(BackgroundBackfillService.DELAY_KEY, "3600",
            BackgroundBackfillService.ENABLED_KEY, "true")), file);
        svc.schedule();

        BootState reloaded = BootState.load(file);
        assertEquals("scheduled", reloaded.backgroundStage,
            "残留 running 无活线程时必须重新调度（旧实现直接 return，后台补数永不启动）");
        assertEquals("2021-11-19", reloaded.backgroundSinceDate, "续跑口径必须保留");
    }

    @Test
    void staleScheduledStageIsRescheduled(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("boot.json");
        var state = new BootState();
        state.stage = "ready";
        state.backgroundStage = "scheduled";
        state.backgroundSinceDate = "2022-01-01";
        state.save(file);

        var svc = service(symbols(Map.of(BackgroundBackfillService.DELAY_KEY, "3600",
            BackgroundBackfillService.ENABLED_KEY, "true")), file);
        svc.schedule();

        BootState reloaded = BootState.load(file);
        assertEquals("scheduled", reloaded.backgroundStage);
        assertEquals("2022-01-01", reloaded.backgroundSinceDate);
    }

    @Test
    void doneStageIsNotRescheduled(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("boot.json");
        var state = new BootState();
        state.stage = "ready";
        state.backgroundStage = "done";
        state.save(file);

        var svc = service(symbols(Map.of(BackgroundBackfillService.DELAY_KEY, "3600",
            BackgroundBackfillService.ENABLED_KEY, "true")), file);
        svc.schedule();

        assertEquals("done", BootState.load(file).backgroundStage, "已完成的后台补数不得重跑");
    }

    @Test
    void clampIntParsing() {
        assertEquals(5, BackgroundBackfillService.clampInt(null, 5, 1, 10));
        assertEquals(5, BackgroundBackfillService.clampInt(" ", 5, 1, 10));
        assertEquals(5, BackgroundBackfillService.clampInt("abc", 5, 1, 10));
        assertEquals(1, BackgroundBackfillService.clampInt("0", 5, 1, 10));
        assertEquals(10, BackgroundBackfillService.clampInt("11", 5, 1, 10));
        assertEquals(7, BackgroundBackfillService.clampInt("7", 5, 1, 10));
    }
}
