package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.GarpStrategy;
import com.jujin.agent.backtest.trade.MomentumStrategy;
import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.ExitReason;
import com.jujin.agent.backtest.trade.ValueStrategy;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.Market;
import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.StrategyDef;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 策略定义、权重、校准生成器单元测试。
 */
class StrategyTest {

    @Test
    void testStrategyDefFromId() {
        assertEquals(StrategyDef.MOMENTUM, StrategyDef.fromId("momentum"));
        assertEquals(StrategyDef.MOMENTUM, StrategyDef.fromId("trend"));
        assertEquals(StrategyDef.VALUE, StrategyDef.fromId("value"));
        assertEquals(StrategyDef.VALUE, StrategyDef.fromId("valuecontrarian"));
        assertEquals(StrategyDef.GARP, StrategyDef.fromId("garp"));
        assertEquals(StrategyDef.GARP, StrategyDef.fromId("growth"));
    }

    @Test
    void testDefaultWeightsSumToOne() {
        for (var def : StrategyDef.values()) {
            double sum = 0;
            for (double w : def.weights()) sum += w;
            assertEquals(1.0, sum, 0.001, def.id() + " weights should sum to 1");
        }
    }

    @Test
    void testMomentumStrategyConstruct() {
        var ms = new MomentumStrategy(StrategyParams.momentum().trade(),
            StrategyParams.momentum().timing());
        assertEquals(StrategyDef.MOMENTUM, ms.definition());
    }

    @Test
    void testBearExitConfirmCountsConsecutiveWeakDays() {
        var ms = new MomentumStrategy(StrategyParams.momentum().trade(),
            StrategyParams.momentum().timing()).withBearExitConfirm(3);
        var pos = new Position("000001", "测试股", StrategyDef.MOMENTUM.id(),
            100, 10, LocalDate.of(2025, 1, 2),
            LocalDate.of(2025, 1, 2), 10);
        var d = LocalDate.of(2025, 3, 3);

        // 连续弱势第1、2天: 不批量清仓
        for (int i = 0; i < 2; i++) {
            var orders = ms.evaluate(d.plusDays(i), snapshot(d.plusDays(i), 0),
                List.of(pos), 1_000_000, List.of());
            assertTrue(orders.stream().noneMatch(o ->
                o instanceof Order.Exit x && x.reason() == ExitReason.MANUAL),
                "连续弱势第" + (i + 1) + "天不应熊市空仓");
        }
        // 连续弱势第3天: 才触发熊市空仓
        var orders3 = ms.evaluate(d.plusDays(2), snapshot(d.plusDays(2), 0),
            List.of(pos), 1_000_000, List.of());
        assertTrue(orders3.stream().anyMatch(o ->
            o instanceof Order.Exit x && x.reason() == ExitReason.MANUAL),
            "连续弱势第3天应熊市空仓");
    }

    @Test
    void testReentryConfirmWaitsForStrongStreak() {
        var ms = new MomentumStrategy(StrategyParams.momentum().trade(),
            StrategyParams.momentum().timing()).withReentryConfirm(2);
        var score = new StockScore("000001", "测试股", "测试",
            80, 80, 80, 80, 80, 80, 80, 80, 80);
        var d = LocalDate.of(2025, 3, 3);

        // 强势第1天: 空仓不得入场
        var day1 = ms.evaluate(d, snapshot(d, 2), List.of(), 1_000_000, List.of(score));
        assertTrue(day1.stream().noneMatch(o -> o instanceof Order.Enter),
            "强势第1天空仓不应入场");
        // 强势第2天: 允许入场
        var day2 = ms.evaluate(d.plusDays(1), snapshot(d.plusDays(1), 2),
            List.of(), 1_000_000, List.of(score));
        assertTrue(day2.stream().anyMatch(o -> o instanceof Order.Enter),
            "连续强势第2天应允许入场");
    }

    private static MarketSnapshot snapshot(LocalDate date, int regime) {
        return new MarketSnapshot(date, Market.CN,
            Map.of("000001", 10.0), Map.of(), Map.of("000001", false),
            0, 0, 60, 0, regime, null, c -> List.of("测试"));
    }

    @Test
    void testWeeklyTrendBrokenAndRestored() {
        var base = LocalDate.of(2025, 1, 6);
        List<KLineBar> weekly = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            weekly.add(new KlineStore.Bar(base.plusWeeks(i),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, 1000, BigDecimal.ZERO));
        }
        // 最新周收盘 8 < 5周均线(10) → 趋势破坏
        weekly.add(new KlineStore.Bar(base.plusWeeks(9),
            BigDecimal.valueOf(8), BigDecimal.valueOf(8), BigDecimal.valueOf(8),
            BigDecimal.valueOf(8), 1000, BigDecimal.ZERO));
        assertTrue(ScoringSignalProvider.weeklyTrendBroken(weekly), "周K跌破5周线应判定趋势破坏");
        assertFalse(ScoringSignalProvider.weeklyTrendRestored(weekly));
        // 最新周收盘 12 > 5周均线 → 趋势恢复
        weekly.set(9, new KlineStore.Bar(base.plusWeeks(9),
            BigDecimal.valueOf(12), BigDecimal.valueOf(12), BigDecimal.valueOf(12),
            BigDecimal.valueOf(12), 1000, BigDecimal.ZERO));
        assertTrue(ScoringSignalProvider.weeklyTrendRestored(weekly), "周K收复5周线应判定趋势恢复");
        assertFalse(ScoringSignalProvider.weeklyTrendBroken(weekly));
        // 数据不足 6 根 → 不判定
        assertFalse(ScoringSignalProvider.weeklyTrendBroken(List.of()));
        assertFalse(ScoringSignalProvider.weeklyTrendRestored(List.of()));
    }

    @Test
    void testValueStrategyConstruct() {
        var vs = new ValueStrategy(StrategyParams.value().trade(),
            StrategyParams.value().timing());
        assertEquals(StrategyDef.VALUE, vs.definition());
    }

    @Test
    void testGarpStrategyConstruct() {
        var gs = new GarpStrategy(StrategyParams.garp().trade(),
            StrategyParams.garp().timing());
        assertEquals(StrategyDef.GARP, gs.definition());
    }

    @Test
    void testWeightCalibratorCandidates() {
        double[] base = {0.28, 0.20, 0.32, 0.20};

        // steps=1 → ±5pp
        var candidates1 = WeightCalibrator.generateCandidates(base, 1);
        assertTrue(candidates1.size() >= 5, "steps=1 should generate ≥5 candidates, got " + candidates1.size());
        assertTrue(candidates1.size() <= 15, "steps=1 should generate ≤15 candidates, got " + candidates1.size());

        // base included
        assertTrue(candidates1.stream().anyMatch(w -> Arrays.equals(w, base)));

        // 验证所有候选权重归一化
        for (double[] w : candidates1) {
            double sum = 0;
            for (double v : w) sum += v;
            assertEquals(1.0, sum, 0.01, "weights should sum to ~1.0 (sum=" + sum + ")");
            for (double v : w) {
                assertTrue(v >= 0 && v <= 1, "weight " + v + " out of [0,1]");
            }
        }

        // steps=2 → ±2.5pp, 更多候选
        var candidates2 = WeightCalibrator.generateCandidates(base, 2);
        assertTrue(candidates2.size() >= candidates1.size(),
            "steps=2 should generate at least as many as steps=1");
    }

    @Test
    void testCalibrationScore() {
        var m = new BacktestMetrics(0.1, 0.05, 0.08, -0.02,
            1.5, 1.2, 0.15, 0.33, 0.55, 0.60, 100, 20);
        double score = WeightCalibrator.calibrationScore(m);
        assertTrue(score > 0, "positive metrics should give positive score");
        // sharpe=1.5, sortino=1.2, calmar=0.33
        // 统一累计口径: excessRet = 0.10-0.08 = 0.02, excessRiskRatio = 0.02/0.15 = 0.1333
        // score = 1.5*0.4 + 1.2*0.2 + 0.33*0.2 + 0.1333*0.2 = 0.6+0.24+0.066+0.0267 = 0.9327
        assertEquals(0.9327, score, 0.01);
    }

    @Test
    void testBacktestConfigValidation() {
        var d1 = LocalDate.of(2026, 1, 1);
        var d2 = LocalDate.of(2026, 6, 1);
        var c = BacktestConfig.standard(d1, d2);
        assertEquals(d1, c.startDate());
        assertEquals(d2, c.endDate());
        assertEquals(BacktestConfig.DEFAULT_BENCHMARK, c.benchmarkCode());

        assertThrows(IllegalArgumentException.class,
            () -> BacktestConfig.standard(d2, d1)); // start > end
    }

    @Test
    void testFillModel() {
        var market = new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate d, Market m) { return null; }
            @Override public java.util.OptionalDouble closingPrice(String c, Market m, LocalDate d) {
                return java.util.OptionalDouble.empty();
            }
            @Override public java.util.OptionalDouble openPrice(String c, Market m, LocalDate d) {
                return java.util.OptionalDouble.of(15.5);
            }
            @Override public java.util.OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int ml) {
                return java.util.OptionalDouble.empty();
            }
        };
        double price = FillModel.nextOpen().fillPrice("000001",
            LocalDate.of(2026, 6, 1), Market.CN, market);
        assertEquals(15.5, price, 0.01);
    }
}
