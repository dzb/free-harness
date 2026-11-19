package com.jujin.harness.app.boot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 首启状态持久化（docs/first-run.md §9）：往返、缺失/损坏容错。 */
class BootStateTest {

    @Test
    void roundTrip(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("runtime/boot.json");
        var state = new BootState();
        state.stage = "collecting";
        state.mode = "fast";
        state.sinceDate = "2025-11-19";
        state.startedAt = "2026-11-19T00:00:00Z";
        state.watchlist.add("600519");
        state.watchlist.add("000333");
        state.skipped.add("000333");
        state.error = null;
        state.backgroundStage = "scheduled";
        state.backgroundSinceDate = "2021-11-19";
        state.save(file);

        var loaded = BootState.load(file);
        assertEquals("collecting", loaded.stage);
        assertEquals("fast", loaded.mode);
        assertEquals("2025-11-19", loaded.sinceDate);
        assertEquals(java.util.List.of("600519", "000333"), loaded.watchlist);
        assertEquals(java.util.List.of("000333"), loaded.skipped);
        assertNull(loaded.error);
        assertEquals("scheduled", loaded.backgroundStage);
        assertEquals("2021-11-19", loaded.backgroundSinceDate);
    }

    @Test
    void missingFileIsPending(@TempDir Path dir) {
        var state = BootState.load(dir.resolve("nope.json"));
        assertEquals("pending", state.stage);
        assertTrue(state.watchlist.isEmpty());
    }

    @Test
    void corruptFileDegradesToPending(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("boot.json");
        Files.writeString(file, "{not json");
        var state = BootState.load(file);
        assertEquals("pending", state.stage);
    }

    @Test
    void completedStageSurvives(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("boot.json");
        var state = new BootState();
        state.stage = "ready";
        state.completedAt = "2026-11-19T01:00:00Z";
        state.save(file);
        assertEquals("ready", BootState.load(file).stage);
    }
}
