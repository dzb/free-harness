package com.jujin.harness.app.boot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * BootstrapService 的可测部分：无外部依赖时的状态聚合、跳过语义与持久化。
 * 真实采集/就绪判定由集成环境（AgentAppSmokeTest + CI）覆盖。
 */
class BootstrapServiceTest {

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
