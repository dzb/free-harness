package com.jujin.harness.backtest;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.FillModel;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;

import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.strategy.garp.GarpParams;
import com.jujin.harness.strategy.garp.GarpStrategy;
import com.jujin.harness.strategy.momentum.MomentumParams;
import com.jujin.harness.strategy.momentum.MomentumStrategy;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.strategy.value.ValueParams;
import com.jujin.harness.strategy.value.ValueStrategy;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.ScoringProfile;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 策略定义、权重、校准生成器单元测试。
 */
class StrategyTest {

    @Test
    void testStrategyDefFromId() {
        assertEquals(ScoringProfile.MOMENTUM, ScoringProfile.fromId("momentum"));
        assertEquals(ScoringProfile.MOMENTUM, ScoringProfile.fromId("trend"));
        assertEquals(ScoringProfile.VALUE, ScoringProfile.fromId("value"));
        assertEquals(ScoringProfile.VALUE, ScoringProfile.fromId("valuecontrarian"));
        assertEquals(ScoringProfile.GARP, ScoringProfile.fromId("garp"));
        assertEquals(ScoringProfile.GARP, ScoringProfile.fromId("growth"));
    }

    @Test
    void testMomentumStrategyConstruct() {
        var ms = new MomentumStrategy(MomentumParams.defaults());
        assertEquals("momentum", ms.strategyId());
    }

    @Test
    void testBearExitConfirmCountsConsecutiveWeakDays() {
        var ms = new MomentumStrategy(MomentumParams.defaults()).withBearExitConfirmTradingDays(3);
        var pos = new Position("000001", "测试股", ScoringProfile.MOMENTUM.id(),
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
        var ms = new MomentumStrategy(MomentumParams.defaults()).withReentryConfirmTradingDays(2);
        var score = new StockScore("000001", "测试股", "测试",
            80, 80, 80, 80, 80, 80, 80, 80, 80, 80);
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
            weekly.add(new KLineStore.Bar(base.plusWeeks(i),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, 1000, BigDecimal.ZERO));
        }
        // 最新周收盘 8 < 5周均线(10) → 趋势破坏
        weekly.add(new KLineStore.Bar(base.plusWeeks(9),
            BigDecimal.valueOf(8), BigDecimal.valueOf(8), BigDecimal.valueOf(8),
            BigDecimal.valueOf(8), 1000, BigDecimal.ZERO));
        assertTrue(ScoringSignalProvider.weeklyTrendBroken(weekly), "周K跌破5周线应判定趋势破坏");
        assertFalse(ScoringSignalProvider.weeklyTrendRestored(weekly));
        // 最新周收盘 12 > 5周均线 → 趋势恢复
        weekly.set(9, new KLineStore.Bar(base.plusWeeks(9),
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
        var vs = new ValueStrategy(ValueParams.defaults());
        assertEquals("value", vs.strategyId());
    }

    @Test
    void testGarpStrategyConstruct() {
        var gs = new GarpStrategy(GarpParams.defaults());
        assertEquals("garp", gs.strategyId());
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
