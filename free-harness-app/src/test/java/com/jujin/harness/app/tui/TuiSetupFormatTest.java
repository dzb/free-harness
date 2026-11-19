package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TUI /setup 进度格式化（纯函数）：总进度、就绪只数、跳过过滤。 */
class TuiSetupFormatTest {

    @Test
    void formatsPercentAndReadyCount() {
        Map<String, Object> status = Map.of(
            "stage", "collecting",
            "phases", Map.of("phases", Map.of(
                "kline_daily", Map.of("completed", 30, "total", 100),
                "fundamentals", Map.of("completed", 10, "total", 50))),
            "watchlist", List.of(
                Map.of("klineReady", true, "fundamentalsReady", true, "skipped", false),
                Map.of("klineReady", false, "fundamentalsReady", false, "skipped", false),
                Map.of("klineReady", false, "fundamentalsReady", false, "skipped", true)));

        assertEquals("进度 26% · 已就绪 1/2 · 阶段 collecting",
            TuiMain.formatSetupProgress(status));
    }

    @Test
    void emptyStatusDefaults() {
        assertEquals("进度 0% · 已就绪 0/0 · 阶段 pending",
            TuiMain.formatSetupProgress(Map.of()));
    }

    @Test
    void llmConfiguredDetection() {
        assertTrue(TuiMain.llmConfigured(Map.of("llm", Map.of("configured", true))));
        assertFalse(TuiMain.llmConfigured(Map.of("llm", Map.of("configured", false))));
        assertFalse(TuiMain.llmConfigured(Map.of()));
        assertFalse(TuiMain.llmConfigured(null));
    }

    @Test
    void allSkippedLeavesZeroActive() {
        Map<String, Object> status = Map.of(
            "stage", "failed",
            "watchlist", List.of(
                Map.of("klineReady", false, "fundamentalsReady", false, "skipped", true)));
        assertEquals("进度 0% · 已就绪 0/0 · 阶段 failed",
            TuiMain.formatSetupProgress(status));
    }
}
