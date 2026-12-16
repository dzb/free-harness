package com.jujin.harness.backtest;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.engine.BacktestResult;
import com.jujin.harness.backtest.portfolio.DailyRecord;
import com.jujin.harness.backtest.report.BacktestMetrics;

import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/**
 * BacktestMetrics 和 BacktestEngine 计算结果测试。
 */
class BacktestMetricsTest {

    @Test
    void testEmptyMetrics() {
        var e = BacktestMetrics.EMPTY;
        assertEquals(0, e.totalReturn());
        assertEquals(0, e.tradeWinRate());
        assertEquals(0, e.totalPeriods());
    }

    @Test
    void testToJsonIncludesTradeWinRate() {
        var m = new BacktestMetrics(0.1, 0.05, 0.08, -0.02,
            1.5, 1.2, 0.15, 0.33, 0.550, 0.600,
            100, 20);
        var json = m.toJson();
        assertEquals(0.55, (double) json.get("winRate"), 0.001);
        assertEquals(0.6, (double) json.get("tradeWinRate"), 0.001);
        assertTrue(json.containsKey("tradeWinRate"));
    }

    @Test
    void testSharpeCalculation() {
        // 全部正收益 → 年化夏普为正，且快照口径与 LiveBacktestMetrics 一致。
        var live = com.jujin.harness.backtest.report.LiveBacktestMetrics.detached(1_000_000);
        double nav = 1_000_000;
        for (int i = 0; i < 252; i++) {
            nav *= 1.001; // 每天 0.1%
            var d = LocalDate.of(2026, 1, 1).plusDays(i);
            if (d.getDayOfWeek().getValue() > 5) continue;
            live.record(new DailyRecord(d, nav, 1.0 + i * 0.0005,
                500000, nav - 500000, 0, List.of(), List.of()));
        }
        var snap = live.snapshot();
        assertTrue(snap.sharpe() > 0, "稳定正收益的夏普应为正: " + snap);
        assertEquals(0.0, snap.maxDrawdown(), 1e-9, "单调上涨回撤为 0");
        assertEquals(1.0, snap.winRate(), 1e-9, "全部正收益日胜率 1");
        assertEquals(0.25, BacktestMetrics.round4(0.25004), 1e-9);
    }

    @Test
    void testResultToJson() {
        var config = BacktestConfig.standard(
            LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 1));
        var metrics = new BacktestMetrics(0.15, 0.10, 0.08, 0.03,
            1.2, 0.9, 0.20, 0.50, 0.550, 0.600,
            120, 15);
        var records = List.<DailyRecord>of();
        var result = new BacktestResult(config, "momentum", records, metrics);
        var json = result.toJson();

        assertEquals("momentum", json.get("strategyId"));
        assertNotNull(json.get("config"));
        assertNotNull(json.get("metrics"));
    }
}
