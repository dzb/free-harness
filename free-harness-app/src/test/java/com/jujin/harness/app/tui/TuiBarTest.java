package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 横向进度条、百分比口径、启动档位判定（纯函数）。 */
class TuiBarTest {

    // ── hbar ────────────────────────────────────────────────

    @Test
    void barAtBoundaries() {
        String zero = TuiTerminal.hbar(0, 20);
        assertTrue(zero.startsWith("[") && zero.endsWith("] 0%"), zero);
        assertEquals(20, zero.chars().filter(c -> c == '░').count());
        assertEquals(0, zero.chars().filter(c -> c == '█').count());

        String half = TuiTerminal.hbar(50, 20);
        assertEquals(10, half.chars().filter(c -> c == '█').count());
        assertEquals(10, half.chars().filter(c -> c == '░').count());
        assertTrue(half.endsWith("50%"));

        String full = TuiTerminal.hbar(100, 20);
        assertEquals(20, full.chars().filter(c -> c == '█').count());
        assertEquals(0, full.chars().filter(c -> c == '░').count());
        assertTrue(full.endsWith("100%"));
    }

    @Test
    void percentOutOfRangeIsClamped() {
        assertEquals(TuiTerminal.hbar(100, 20), TuiTerminal.hbar(140, 20), "超量钳到 100");
        assertEquals(TuiTerminal.hbar(0, 20), TuiTerminal.hbar(-30, 20), "负数钳到 0");
    }

    @Test
    void widthIsClampedToTwentyFortyEight() {
        assertEquals(20, barCells(TuiTerminal.hbar(50, 5)), "小于最小宽度 → 20 格");
        assertEquals(48, barCells(TuiTerminal.hbar(50, 999)), "超过最大宽度 → 48 格");
        assertEquals(30, barCells(TuiTerminal.hbar(50, 30)));
    }

    private static int barCells(String bar) {
        String inner = bar.substring(1, bar.indexOf(']'));
        return inner.length();
    }

    // ── 百分比口径（与 WebUI 一致：phases.phases 各阶段 completed/total 汇总） ──

    @Test
    void overallPercentAggregatesPhases() {
        var status = Map.<String, Object>of("phases", Map.of("phases", Map.of(
            "kline_daily", Map.of("completed", 30, "total", 100),
            "fundamentals", Map.of("completed", 10, "total", 50))));
        // (30+10)/(100+50) = 26%
        assertEquals(26, TuiTerminal.overallPercent(status));
    }

    @Test
    void overallPercentIgnoresZeroTotalsAndCaps() {
        assertEquals(0, TuiTerminal.overallPercent(Map.of()));

        Map<String, Object> zeroTotal = Map.of("phases", Map.of("phases", Map.of(
            "news", Map.of("completed", 0, "total", 0))));
        assertEquals(0, TuiTerminal.overallPercent(zeroTotal), "total=0 的阶段不参与汇总");

        Map<String, Object> overDone = Map.of("phases", Map.of("phases", Map.of(
            "news", Map.of("completed", 200, "total", 100))));
        assertEquals(100, TuiTerminal.overallPercent(overDone), "超采也封顶 100");
    }

    @Test
    void overallPercentMatchesExistingSetupFormat() {
        // 与旧 formatSetupProgress 同口径：两处不能算出不同数字
        var status = Map.<String, Object>of("phases", Map.of("phases", Map.of(
            "kline_daily", Map.of("completed", 30, "total", 100),
            "fundamentals", Map.of("completed", 10, "total", 50))));
        assertTrue(TuiTerminal.formatSetupProgress(status).contains(TuiTerminal.overallPercent(status) + "%"));
    }

    // ── 档位判定（只用后端 /api/boot/status） ────────────────

    private static Map<String, Object> status(boolean ready, boolean llm, boolean anyKline) {
        return Map.of(
            "ready", ready,
            "llm", Map.of("configured", llm),
            "watchlist", List.of(
                Map.of("klineReady", anyKline, "fundamentalsReady", false, "skipped", false)));
    }

    @Test
    void tierAWhenReady() {
        assertEquals(0, TuiTerminal.tier(status(true, false, false)), "ready=true 就是 A 档，与 LLM 无关");
    }

    @Test
    void tierBWhenUsableButNotReady() {
        assertEquals(1, TuiTerminal.tier(status(false, true, true)));
    }

    @Test
    void tierCWhenUnusable() {
        assertEquals(2, TuiTerminal.tier(status(false, false, true)), "LLM 未配置 → C");
        assertEquals(2, TuiTerminal.tier(status(false, true, false)), "没有可用 K 线 → C");
    }

    @Test
    void skippedCodeDoesNotCountAsUsable() {
        var st = Map.<String, Object>of(
            "ready", false,
            "llm", Map.of("configured", true),
            "watchlist", List.of(
                Map.of("klineReady", true, "skipped", true)));
        assertEquals(2, TuiTerminal.tier(st), "已跳过的自选不算可用");
    }

    @Test
    void blockingReasonExplainsWhatToFix() {
        assertEquals("LLM 未配置", TuiTerminal.blockingReason(status(false, false, false)));
        assertEquals("自选无可用数据", TuiTerminal.blockingReason(status(false, true, false)));
        assertEquals("基准指数缺失", TuiTerminal.blockingReason(Map.of(
            "ready", false,
            "llm", Map.of("configured", true),
            "benchmarkReady", false,
            "watchlist", List.of(Map.of("klineReady", true, "skipped", false)))));
    }

    // ── 一行状态条 ──────────────────────────────────────────

    @Test
    void statusLineCarriesBarAndReadyCount() {
        var st = Map.<String, Object>of(
            "ready", false,
            "llm", Map.of("configured", true),
            "phases", Map.of("phases", Map.of(
                "kline_daily", Map.of("completed", 5, "total", 10))),
            "watchlist", List.of(
                Map.of("klineReady", true, "fundamentalsReady", true, "skipped", false),
                Map.of("klineReady", false, "fundamentalsReady", false, "skipped", false)));
        String line = TuiTerminal.statusLine(st, 20, "  ");
        assertTrue(line.contains("采集进度"), line);
        assertTrue(line.contains("已就绪 1/2 只"), line);
        assertTrue(line.contains("50%"), line);
    }

    @Test
    void statusLineShowsBlockingReasonOnlyInTierC() {
        var tierC = Map.<String, Object>of(
            "ready", false, "llm", Map.of("configured", false),
            "watchlist", List.of(Map.of("klineReady", false, "skipped", false)));
        assertTrue(TuiTerminal.statusLine(tierC, 20, "  ").contains("待配置: LLM 未配置"));

        var tierB = status(false, true, true);
        assertFalse(TuiTerminal.statusLine(tierB, 20, "  ").contains("待配置"));
    }
}
