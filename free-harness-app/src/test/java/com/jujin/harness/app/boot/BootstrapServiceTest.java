package com.jujin.harness.app.boot;

import com.jujin.harness.kernel.DataLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BootstrapService 的可测部分：无外部依赖时的状态聚合、跳过语义与持久化。
 * 真实采集/就绪判定由集成环境（AgentAppSmokeTest + CI）覆盖。
 */
class BootstrapServiceTest {

    @TempDir
    Path sandbox;

    @BeforeEach
    void isolateDataDir() {
        // status() 会读 DataLayout（数据落点 + layout 字段），沙箱隔离避免写进真实数据目录
        System.setProperty("harness.home", sandbox.toString());
    }

    @AfterEach
    void clear() {
        System.clearProperty("harness.home");
        System.clearProperty("harness.data.dir");
    }

    private static BootstrapService bare(Path stateFile) {
        return new BootstrapService(null, null, null, null, null, null, null, null, null, null,
            stateFile);
    }

    @Test
    void freshStatusIsNotReadyAndShowsDefaults(@TempDir Path dir) {
        var service = bare(dir.resolve("runtime/boot.json"));
        Map<String, Object> status = service.status();

        assertEquals("pending", status.get("stage"));
        assertEquals(false, status.get("ready"));
        @SuppressWarnings("unchecked")
        var watchlist = (List<Map<String, Object>>) status.get("watchlist");
        assertEquals(10, watchlist.size(), "无自选时回退预置 10 只供准备页展示");
        assertEquals("600519", watchlist.get(0).get("code"));
        assertEquals(false, watchlist.get(0).get("klineReady"));
    }

    @Test
    void notReadyReasonShowsBarsAndFundamentalYears() {
        var kline = new BootstrapService.KlineReadiness(
            java.time.LocalDate.of(2020, 1, 2), 180, 250, false);
        assertEquals("日线 180 根 < 250；财报年度 1 < 2",
            BootstrapService.notReadyReason(kline, 1));
        assertTrue(BootstrapService.notReadyReason(
            new BootstrapService.KlineReadiness(java.time.LocalDate.of(2020, 1, 2), 300, 250, true), 2).isEmpty());
    }

    @Test
    void postSinceIpoWithEnoughBarsIsReady() {
        // 301358 湖南裕能 2023-02-09 上市，since=2023-01-01；不能因为最早 K 线晚于
        // since 就永远判未就绪（这正是 TUI 长期停在 15/16 的原因）。
        var today = java.time.LocalDate.of(2026, 12, 7);
        assertTrue(BootstrapService.klineReadyFor(java.time.LocalDate.of(2023, 2, 9), 929, today));
        assertFalse(BootstrapService.klineReadyFor(java.time.LocalDate.of(2023, 2, 9), 249, today));
        assertTrue(BootstrapService.klineReadyFor(java.time.LocalDate.of(2023, 2, 9), 250, today));
        // 上市不足 1 年：有 120 根即可就绪；119 根仍不足
        assertTrue(BootstrapService.klineReadyFor(java.time.LocalDate.of(2026, 6, 9), 120, today));
        assertFalse(BootstrapService.klineReadyFor(java.time.LocalDate.of(2026, 6, 9), 119, today));
        assertFalse(BootstrapService.klineReadyFor(null, 929, today));
    }

    @Test
    void skipStockPersistsAndMarksDegraded(@TempDir Path dir) {
        Path file = dir.resolve("runtime/boot.json");
        var service = bare(file);

        Map<String, Object> status = service.skipStock("600519");
        assertTrue(Files.exists(file), "跳过必须落盘（重启可续）");
        assertEquals(List.of("600519"), status.get("skipped"));

        @SuppressWarnings("unchecked")
        var watchlist = (List<Map<String, Object>>) status.get("watchlist");
        assertTrue(Boolean.TRUE.equals(watchlist.get(0).get("skipped")));

        // 重复跳过幂等
        assertEquals(List.of("600519"), service.skipStock("600519").get("skipped"));
    }

    @Test
    void skipStockRejectsInvalidCode(@TempDir Path dir) {
        var service = bare(dir.resolve("boot.json"));
        assertThrows(IllegalArgumentException.class, () -> service.skipStock("60051"));
        assertThrows(IllegalArgumentException.class, () -> service.skipStock(null));
    }

    @Test
    void startWithoutBackfillFailsLoudly(@TempDir Path dir) {
        var service = bare(dir.resolve("boot.json"));
        assertThrows(IllegalStateException.class,
            () -> service.start(List.of("600519"), 1));
    }

    @Test
    void compactPhasesDropsDetailsAndNormalizesTotal() {
        var raw = new LinkedHashMap<String, Object>();
        raw.put("status", "running");
        raw.put("phases", Map.of(
            "kline_daily", Map.of("status", "done", "completed", 5268, "total", 1,
                "errors", List.of("a", "b"), "doneCodes", List.of("600519")),
            "news", Map.of("status", "pending", "completed", 0, "total", 5579,
                "errors", List.of())));

        Map<String, Object> out = BootstrapService.compactPhases(raw);

        @SuppressWarnings("unchecked")
        var phases = (Map<String, Object>) out.get("phases");
        @SuppressWarnings("unchecked")
        var kd = (Map<String, Object>) phases.get("kline_daily");
        assertEquals("done", kd.get("status"));
        assertEquals(5268, kd.get("completed"));
        assertEquals(5268, kd.get("total"), "total 归一到 ≥ completed");
        assertEquals(2, kd.get("errorCount"));
        assertFalse(kd.containsKey("errors"), "轮询接口不得带 errors 明细");
        assertFalse(kd.containsKey("doneCodes"), "轮询接口不得带 doneCodes");
        @SuppressWarnings("unchecked")
        var news = (Map<String, Object>) phases.get("news");
        assertEquals(5579, news.get("total"));
        assertEquals(0, news.get("errorCount"));
    }

    @Test
    void compactPhasesToleratesEmptyProgress() {
        assertTrue(BootstrapService.compactPhases(null).isEmpty());
        Map<String, Object> empty = BootstrapService.compactPhases(Map.of());
        assertTrue(empty.containsKey("phases"));
        assertTrue(((Map<?, ?>) empty.get("phases")).isEmpty());
    }

    // ── 数据落点（layout）与搬家常识别 ─────────────────────

    @Test
    void statusReportsLayout(@TempDir Path dir) {
        var service = bare(dir.resolve("boot.json"));
        Map<String, Object> status = service.status();

        @SuppressWarnings("unchecked")
        var layout = (Map<String, Object>) status.get("layout");
        assertNotNull(layout, "/api/boot/status 必须带 layout");
        assertEquals(DataLayout.homeDir().toString(), layout.get("homeDir"));
        assertEquals(DataLayout.appDir().toString(), layout.get("appDir"));
        assertEquals(DataLayout.appDirSource(), layout.get("appDirSource"));
        assertEquals(DataLayout.dataDir().toString(), layout.get("dataDir"));
        assertEquals(DataLayout.dataDirSource(), layout.get("dataSource"));
        assertEquals(DataLayout.configDir().toString(), layout.get("configDir"));
        assertEquals(DataLayout.logsDir().toString(), layout.get("logsDir"));
        assertEquals(DataLayout.runtimeDir().toString(), layout.get("runtimeDir"));
    }

    @Test
    void movedDataDirResetsToFirstRun(@TempDir Path dir) throws Exception {
        // boot.json 记的是另一个数据目录（换过安装目录 / 改过 HARNESS_DATA_DIR）。
        // 直接写 JSON：save() 会盖章当次解析结果，模拟不出「搬到别处」的旧文件。
        Path file = dir.resolve("boot.json");
        Files.writeString(file,
            "{\"stage\":\"ready\",\"dataDir\":\"/somewhere/else/data\"}");

        var status = bare(file).status();

        // 本次解析与记录不一致 → 视为首启（数据本就不在，故不会立刻又 ready）
        assertEquals("pending", status.get("stage"));
        BootState reloaded = BootState.load(file);
        assertEquals("pending", reloaded.stage);
        assertEquals(DataLayout.dataDir().toString(), reloaded.dataDir,
            "重置后必须盖章本次解析的目录，否则每次启动都会再判一次");

        // 第二次调用不再判为搬家（已盖章）→ 保持 pending 而不是反复重置
        assertEquals("pending", bare(file).status().get("stage"));
    }

    // ── 采集窗口 / 地板 / defer / 限流重试 ────────────────

    @Test
    void defaultSinceIsYearAlignedThreeYears(@TempDir Path dir) {
        var service = bare(dir.resolve("boot.json"));
        var expected = com.jujin.harness.market.collect.CollectSettings.yearAlignedSince(
            com.jujin.harness.market.TimeUtils.nowCn(), 3);

        assertEquals(expected, service.defaultSince());
        assertEquals(1, expected.getMonthValue(), "起点必须年初对齐（1 月 1 日）");
        assertEquals(expected.getYear(), com.jujin.harness.market.TimeUtils.nowCn().getYear() - 3);
    }

    @Test
    void historyYearsFollowsConfigAndClamps(@TempDir Path dir) {
        var symbols = new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String name) {
                return com.jujin.harness.market.collect.CollectSettings.HISTORY_YEARS_KEY.equals(name)
                    ? "7" : null;
            }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return null;
            }
            @Override public String expand(String input) { return input; }
        };
        var service = new BootstrapService(null, null, null, null, null, null, null, null, null,
            symbols, dir.resolve("boot.json"));
        assertEquals(7, service.historyYears());
    }

    @Test
    void startRejectsSinceBeforeFloor(@TempDir Path dir) {
        // 只有地板晚于默认窗口起点时才可能触发——把地板调到 2030 造出该场景
        com.jujin.harness.market.collect.CollectSettings.setKlineEarliest(LocalDate.of(2030, 1, 1));
        try {
            var service = bare(dir.resolve("boot.json"));
            var e = assertThrows(IllegalArgumentException.class,
                () -> service.start(List.of("600519"), 1));
            assertTrue(e.getMessage().contains("2030-01-01"), "必须写明地板日期: " + e.getMessage());
        } finally {
            com.jujin.harness.market.collect.CollectSettings.setKlineEarliest(null);
        }
    }

    @Test
    void manualStartCancelsPendingDefer(@TempDir Path dir) {
        var service = bare(dir.resolve("boot.json"));
        long token = service.deferTokenValue();
        assertTrue(service.shouldAutoStart(token), "未就绪时 defer 应该会到点自动准备");

        // 手动开始（这里会因 backfill 缺失抛错，但 token 已自增）
        assertThrows(IllegalStateException.class, () -> service.start(List.of("600519"), 1));
        assertFalse(service.shouldAutoStart(token), "手动开始后，在途 defer 必须作废");
    }

    @Test
    void deferTriggersAutoStartWhenNotReady(@TempDir Path dir) {
        Path file = dir.resolve("boot.json");
        var symbols = new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String name) {
                // 延迟设成 1 小时：defer() 起的虚拟线程不会醒来抢跑，
                // 到点动作由本用例直接驱动（延迟 0 会让后台线程与断言竞争 token）
                return BackgroundBackfillService.DELAY_KEY.equals(name) ? "3600" : null;
            }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return null;
            }
            @Override public String expand(String input) { return input; }
        };
        var background = new BackgroundBackfillService(null, null, null, null, symbols, file);
        var service = new BootstrapService(null, null, null, null, null, null, null, null,
            background, null, file);

        service.defer();
        long afterDefer = service.deferTokenValue();
        // 到点动作直接驱动，不等虚拟线程调度（CI 负载下「2 秒内醒来」会 flake）。
        // start() 入口自增 token 是可观察证据：走到 auto-start 就一定变。
        assertTrue(service.shouldAutoStart(afterDefer), "未就绪时到点应自动准备");
        service.deferredStart(afterDefer);
        assertNotEquals(afterDefer, service.deferTokenValue(),
            "defer 到点后必须尝试自动准备（start 会自增 token）");
    }

    @Test
    void retryWaitUsesCooldownAndCaps() {
        assertEquals(30_000L, BootstrapService.retryWaitMs(30_000L, 1), "按剩余冷却等");
        assertEquals(BootstrapService.BENCH_RETRY_CAP_MS,
            BootstrapService.retryWaitMs(600_000L, 2), "冷却 600s 封顶 150s");
        assertEquals(2_000L, BootstrapService.retryWaitMs(0, 1), "未限流时短退避");
        assertEquals(6_000L, BootstrapService.retryWaitMs(0, 3));
    }

    // ── P1-A：观察即落盘 ready，不挑 stage ────────────────

    @Test
    void readinessPersistsFromEveryStage(@TempDir Path dir) throws Exception {
        for (String from : List.of("pending", "failed", "collecting", "ready")) {
            Path file = dir.resolve(from + "-boot.json");
            var state = new BootState();
            state.stage = from;
            state.error = "旧失败原因";   // 每个阶段都带残 error，验证「清 error」
            state.save(file);

            var service = bare(file);
            String stage = service.settleReady(BootState.load(file), true);

            assertEquals("ready", stage, from + " 阶段就绪后必须报 ready");
            BootState reloaded = BootState.load(file);
            assertEquals("ready", reloaded.stage, from + " 阶段就绪后必须**落盘** ready（不是只改返回值）");
            assertNull(reloaded.error, "就绪后必须清掉 error");
            assertNotNull(reloaded.completedAt);
        }
    }

    @Test
    void notReadyKeepsStage(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("boot.json");
        var state = new BootState();
        state.stage = "failed";
        state.error = "数据源限流";
        state.save(file);

        assertEquals("failed", bare(file).settleReady(BootState.load(file), false));
        assertEquals("failed", BootState.load(file).stage, "未就绪不得改阶段");
    }

    @Test
    void statusUsesPersistedSinceDate(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("boot.json");
        var state = new BootState();
        state.sinceDate = "2025-01-01";
        state.stage = "failed";
        state.error = "source down";
        state.save(file);

        var status = bare(file).status();
        assertEquals("2025-01-01", status.get("sinceDate"));
        assertEquals("failed", status.get("stage"));
        assertEquals("source down", status.get("error"));
    }
}
