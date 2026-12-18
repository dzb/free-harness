package com.jujin.harness.backtest;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

import com.jujin.harness.backtest.execution.*;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.CorporateEventStore;
import java.math.BigDecimal;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.policy.ExitRule;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BacktestPortfolioTest {

    private static final LocalDate T0 = LocalDate.of(2026, 6, 1);
    private static final double CAPITAL = 1_000_000;

    @Test void testInitialState() {
        var pm = new BacktestPortfolio(CAPITAL);
        assertEquals(CAPITAL, pm.availableCash(), 0.01);
        assertEquals(CAPITAL, pm.nav(), 0.01);
        assertTrue(pm.positions().isEmpty());
    }

    @Test void testBuyThenSell() {
        var pm = new BacktestPortfolio(CAPITAL);
        var snapshot = dummySnapshot(T0, "000001", 10.0);
        var enter = new Order.Enter("000001", "平安银行", 0, 10.0, "测试买入", 80);
        pm.apply(List.of(enter), snapshot, BacktestConfig.standard(T0, T0));
        assertEquals(1, pm.positionCount());
        var pos = pm.positions().get(0);
        assertEquals(0, pos.shares() % 100, "A股买入必须为 100 股整数倍");
    }

    @Test void testSellInBoardLots() {
        var pm = new BacktestPortfolio(CAPITAL);
        var day1 = dummySnapshot(T0, "000001", 10.0);
        var day2 = dummySnapshot(T0.plusDays(2), "000001", 12.0);
        var config = BacktestConfig.standard(T0, T0.plusDays(2));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 70)), day1, config);
        pm.apply(List.of(new Order.Exit("000001", ExitReason.TAKE_PROFIT, "止盈")), day2, config, Map.of("000001", 12.0));
        assertTrue(pm.positions().isEmpty(), "整手清仓后不应残留持仓");
        assertTrue(pm.availableCash() > 0);
    }

    @Test void testBuySkippedWhenLessThanOneLot() {
        var pm = new BacktestPortfolio(CAPITAL);
        // 200 万/股, 100 万预算买不起 1 手 → 应跳过
        var snapshot = dummySnapshot(T0, "000001", 2_000_000.0);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 2_000_000.0, "买入", 80)), snapshot,
            BacktestConfig.standard(T0, T0));
        assertEquals(0, pm.positionCount(), "不足 1 手不应买入");
    }

    @Test void testPyramidBaseLotEntry() {
        var pm = new BacktestPortfolio(CAPITAL);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80)),
            dummySnapshot(T0, "000001", 10.0), BacktestConfig.standard(T0, T0));
        assertEquals(1, pm.positionCount());
        assertEquals(100, pm.positions().get(0).shares(), 0.001, "底仓应为 1 手(100股)");
        assertEquals(0, pm.positions().get(0).addCount());
    }

    @Test void testPyramidAddOnlyWhenProfitable() {
        // 显式参数: 8% 加仓阈值 + 3 日间隔 + 极小首次加仓比例(1手), 不受默认参数变化影响
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null,
            new BacktestPortfolio.PyramidParams(1, 0.08, 3, 3, 0.0001, 0.20, 0.15, 0.25, 0.10));
        var config = BacktestConfig.standard(T0, T0.plusDays(10));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80)),
            dummySnapshot(T0, "000001", 10.0), config);

        // +5% 未达加仓阈值(8%) → 不加仓
        var d2 = dummySnapshot(T0.plusDays(1), "000001", 10.5);
        pm.revalue(d2);
        pm.apply(pm.generateRiskOrders(d2, d2.date()), d2, config);
        assertEquals(100, pm.positions().get(0).shares(), 0.001, "不获利不加仓");

        // +10% 触发第 1 次加仓(1 手)
        var d3 = dummySnapshot(T0.plusDays(2), "000001", 11.0);
        pm.revalue(d3);
        pm.apply(pm.generateRiskOrders(d3, d3.date()), d3, config);
        var pos = pm.positions().get(0);
        assertEquals(200, pos.shares(), 0.001, "盈利后应加仓 1 手");
        assertEquals(1, pos.addCount());

        // 同日再次评估 → 间隔不足, 不再加仓
        pm.apply(pm.generateRiskOrders(d3, d3.date()), d3, config);
        assertEquals(200, pm.positions().get(0).shares(), 0.001, "加仓应有最小间隔");
    }

    @Test void testPyramidStopLossAt20Percent() {
        var pm = new BacktestPortfolio(CAPITAL);
        var config = BacktestConfig.standard(T0, T0.plusDays(10));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80, 50)),
            dummySnapshot(T0, "000001", 10.0), config);
        var down = dummySnapshot(T0.plusDays(1), "000001", 7.9);
        pm.revalue(down);
        pm.apply(pm.generateRiskOrders(down, down.date()), down, config, Map.of("000001", 7.9));
        assertEquals(0, pm.positionCount(), "亏损超 20% 应清仓止损");
        assertEquals(1, pm.totalExits());
        assertTrue(pm.executedToday().stream().anyMatch(o ->
            o instanceof Order.Exit && ((Order.Exit) o).reason() == ExitReason.STOP_LOSS));
    }

    @Test void testTrailingStopSellsOn15PercentPullback() {
        // addMax=0: 关闭盈利加仓, 只验证移动止盈路径
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null,
            new BacktestPortfolio.PyramidParams(1, 0.08, 3, 0, 0.10, 0.20, 0.15, 0.20, 0.10));
        var config = BacktestConfig.standard(T0, T0.plusDays(10));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80, 50)),
            dummySnapshot(T0, "000001", 10.0), config);

        // 涨到 12 → 峰值 12, 不触发止盈
        var up = dummySnapshot(T0.plusDays(2), "000001", 12.0);
        pm.revalue(up);
        pm.apply(pm.generateRiskOrders(up, up.date()), up, config, Map.of("000001", 12.0));
        assertEquals(1, pm.positionCount(), "创新高不应卖出");

        // 回撤 15% (12 → 10.2) → 减半一次(新语义: 15%减半, 20%才清仓)
        var down = dummySnapshot(T0.plusDays(3), "000001", 10.2);
        pm.revalue(down);
        pm.apply(pm.generateRiskOrders(down, down.date()), down, config, Map.of("000001", 10.2));
        assertEquals(1, pm.positionCount(), "盈利回撤 15% 应减半持有而非清仓");
        assertTrue(pm.executedToday().stream().anyMatch(o ->
            o instanceof Order.Adjust && ((Order.Adjust) o).type() == AdjustType.REDUCE));

        // 继续回撤到 20% (12 → 9.6) → 清仓
        var deeper = dummySnapshot(T0.plusDays(4), "000001", 9.6);
        pm.revalue(deeper);
        pm.apply(pm.generateRiskOrders(deeper, deeper.date()), deeper, config, Map.of("000001", 9.6));
        assertEquals(0, pm.positionCount(), "盈利回撤 20% 应清仓");
        assertTrue(pm.executedToday().stream().anyMatch(o ->
            o instanceof Order.Exit && ((Order.Exit) o).reason() == ExitReason.TAKE_PROFIT));
    }

    @Test void testPeakPreservedAfterPyramidAdd() {
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null,
            new BacktestPortfolio.PyramidParams(1, 0.05, 1, 4, 0.001, 0.20, 0.15, 0.25, 0.10));
        var config = BacktestConfig.standard(T0, T0.plusDays(10));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80, 50)),
            dummySnapshot(T0, "000001", 10.0), config);
        var up = dummySnapshot(T0.plusDays(2), "000001", 12.0);
        pm.revalue(up);
        pm.apply(pm.generateRiskOrders(up, up.date()), up, config);
        var d3 = dummySnapshot(T0.plusDays(3), "000001", 11.0);
        pm.revalue(d3);
        pm.apply(pm.generateRiskOrders(d3, d3.date()), d3, config);
        assertEquals(12.0, pm.positions().get(0).peakPrice(), 0.001, "加仓后峰值应保留");
    }

    @Test void testTrailingReducesHeavyPositionThenExits() {
        // 重仓阈值 3%: 400 股@120=4.8万 > 100万×3% → 走减半路径
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null,
            new BacktestPortfolio.PyramidParams(1, 0.05, 1, 4, 0.001, 0.20, 0.15, 0.25, 0.03));
        var config = BacktestConfig.standard(T0, T0.plusDays(10));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 100.0, "买入", 80)),
            dummySnapshot(T0, "000001", 100.0), config);
        // 110 → 120: 两次加仓后 400 股, 峰值 120
        var up = dummySnapshot(T0.plusDays(2), "000001", 110.0);
        pm.revalue(up);
        pm.apply(pm.generateRiskOrders(up, up.date()), up, config);
        var up2 = dummySnapshot(T0.plusDays(3), "000001", 120.0);
        pm.revalue(up2);
        pm.apply(pm.generateRiskOrders(up2, up2.date()), up2, config);
        assertEquals(400, pm.positions().get(0).shares(), 0.001);
        // 回撤 15%: 120→102, 重仓减半 → 剩 200 股
        var down = dummySnapshot(T0.plusDays(4), "000001", 102.0);
        pm.revalue(down);
        pm.apply(pm.generateRiskOrders(down, down.date()), down, config, Map.of("000001", 102.0));
        assertEquals(200, pm.positions().get(0).shares(), 0.001, "重仓回撤15%应减半");
        // 继续回撤到 25%: 120→90, 全部清仓
        var crash = dummySnapshot(T0.plusDays(5), "000001", 90.0);
        pm.revalue(crash);
        pm.apply(pm.generateRiskOrders(crash, crash.date()), crash, config, Map.of("000001", 90.0));
        assertEquals(0, pm.positionCount(), "重仓回撤25%应清仓");
    }

    @Test void testTrailingStopRequiresScoreConfirmation() {
        var rule = new ExitRule.TrailingStop(0.15, 35, StockScore::momentumScore);
        var pos = new Position("000001", "测试", "momentum", 100, 10.0,
            T0, T0.plusDays(1), 12.0); // 峰值 12
        var ddSnap = dummySnapshot(T0.plusDays(2), "000001", 10.2); // 回撤 15%
        var strong = new StockScore("000001", "测试", "", 0, 0, 0, 0, 0, 60, 0, 0, 0, 0);
        assertTrue(rule.check(pos, Optional.of(strong), ddSnap, T0.plusDays(2)).isEmpty(),
            "回撤15%但动量分强不应出场");
        var weak = new StockScore("000001", "测试", "", 0, 0, 0, 0, 0, 30, 0, 0, 0, 0);
        assertTrue(rule.check(pos, Optional.of(weak), ddSnap, T0.plusDays(2)).isPresent(),
            "回撤15%且动量分跌破应出场");
        var smallDd = dummySnapshot(T0.plusDays(2), "000001", 11.1); // 回撤 7.5%
        assertTrue(rule.check(pos, Optional.of(weak), smallDd, T0.plusDays(2)).isEmpty(),
            "回撤不足15%即使动量弱也不出场");
    }

    @Test void testTrailingReduceNotConsumedWhenOrderUnfilled() {
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null,
            new BacktestPortfolio.PyramidParams(1, 10.0, 1, 0, 0.001, 0.20, 0.10, 0.30, 0.10));
        var config = BacktestConfig.standard(T0, T0.plusDays(10));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80, 2)),
            dummySnapshot(T0, "000001", 10.0), config);
        var peak = dummySnapshot(T0.plusDays(1), "000001", 12.0);
        pm.revalue(peak);
        var down = dummySnapshot(T0.plusDays(2), "000001", 10.7); // 峰值回撤约 10.8%

        var first = pm.generateRiskOrders(down, down.date());
        assertTrue(first.stream().anyMatch(o -> o instanceof Order.Adjust a
            && a.type() == AdjustType.REDUCE), "应产生回撤减半指令");
        // 缺开盘价导致订单未成交：再次评估必须仍能产生同一减半机会
        var second = pm.generateRiskOrders(down, down.date());
        assertTrue(second.stream().anyMatch(o -> o instanceof Order.Adjust a
            && a.type() == AdjustType.REDUCE), "未成交的减半单不能消费风控标记");

        // 实际成交后才标记；同一持仓周期不再重复减半
        pm.apply(first, down, config, Map.of("000001", 10.7));
        assertEquals(100, pm.positions().get(0).shares(), 0.001);
        assertTrue(pm.generateRiskOrders(down, down.date()).stream().noneMatch(
            o -> o instanceof Order.Adjust a && a.type() == AdjustType.REDUCE),
            "成交后同一持仓周期只减半一次");

        // 完全退出后重新建仓，新的持仓周期可以再次触发减半
        pm.apply(List.of(new Order.Exit("000001", ExitReason.TAKE_PROFIT, "清仓")),
            dummySnapshot(T0.plusDays(3), "000001", 10.7), config, Map.of("000001", 10.7));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "再买入", 80, 2)),
            dummySnapshot(T0.plusDays(4), "000001", 10.0), config);
        pm.revalue(dummySnapshot(T0.plusDays(5), "000001", 12.0));
        var down2 = dummySnapshot(T0.plusDays(6), "000001", 10.7);
        assertTrue(pm.generateRiskOrders(down2, down2.date()).stream().anyMatch(
            o -> o instanceof Order.Adjust a && a.type() == AdjustType.REDUCE),
            "清仓后重新建仓应重置减半标记");
    }

    @Test void testPartialReduceKeepsAddCount() {
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null,
            new BacktestPortfolio.PyramidParams(1, 0.05, 1, 4, 0.001, 0.20, 0.15, 0.25, 0.10));
        var config = BacktestConfig.standard(T0, T0.plusDays(10));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80, 2)),
            dummySnapshot(T0, "000001", 10.0), config);
        pm.apply(List.of(new Order.Adjust("000001", AdjustType.ADD, 0, "加仓", 1)),
            dummySnapshot(T0.plusDays(1), "000001", 10.0), config);
        assertEquals(300, pm.positions().get(0).shares(), 0.001);
        assertEquals(1, pm.positions().get(0).addCount());

        pm.apply(List.of(new Order.Adjust("000001", AdjustType.REDUCE, 0.5, "部分减仓")),
            dummySnapshot(T0.plusDays(2), "000001", 10.0), config);
        var after = pm.positions().get(0);
        assertEquals(200, after.shares(), 0.001);
        assertEquals(1, after.addCount(), "部分减仓不得重置加仓次数");
    }

    @Test void testBuyBackAfterTrailingReduce() {
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null,
            new BacktestPortfolio.PyramidParams(1, 0.05, 1, 4, 0.001, 0.20, 0.15, 0.25, 0.03));
        var config = BacktestConfig.standard(T0, T0.plusDays(10));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 100.0, "买入", 80)),
            dummySnapshot(T0, "000001", 100.0), config);
        var up = dummySnapshot(T0.plusDays(2), "000001", 110.0);
        pm.revalue(up);
        pm.apply(pm.generateRiskOrders(up, up.date()), up, config);
        var up2 = dummySnapshot(T0.plusDays(3), "000001", 120.0);
        pm.revalue(up2);
        pm.apply(pm.generateRiskOrders(up2, up2.date()), up2, config);
        // 回撤 15% → 重仓减半: 400 → 200 股, 记录待回补 200 股
        var down = dummySnapshot(T0.plusDays(4), "000001", 102.0);
        pm.revalue(down);
        pm.apply(pm.generateRiskOrders(down, down.date()), down, config, Map.of("000001", 102.0));
        var pos = pm.positions().get(0);
        assertEquals(200, pos.shares(), 0.001, "减半后应剩 200 股");
        assertEquals(200, pos.trailingReducedShares(), 0.001, "应记录待回补股数");
        // 逆击回补 → 恢复 400 股, 待回补清零
        pm.apply(List.of(new Order.Adjust("000001", AdjustType.BUY_BACK, 0, "逆击回补")),
            up2, config, Map.of("000001", 120.0));
        var after = pm.positions().get(0);
        assertEquals(400, after.shares(), 0.001, "回补后应恢复减半前仓位");
        assertEquals(0, after.trailingReducedShares(), 0.001, "回补后待回补清零");
    }

    @Test void testExitWithProfitTracking() {
        var pm = new BacktestPortfolio(CAPITAL);
        var day1 = dummySnapshot(T0, "000001", 10.0);
        var day2 = dummySnapshot(T0.plusDays(2), "000001", 12.0);
        var config = BacktestConfig.standard(T0, T0.plusDays(2));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 70)), day1, config);
        pm.apply(List.of(new Order.Exit("000001", ExitReason.TAKE_PROFIT, "止盈")), day2, config, Map.of("000001", 12.0));
        assertEquals(1, pm.totalExits());
        assertEquals(1, pm.winningTrades());
    }

    @Test void testLimitUpBlocksBuy() {
        var pm = new BacktestPortfolio(CAPITAL);
        var snapshot = new MarketSnapshot(T0, Market.CN, Map.of("000001", 11.0), Map.of(), Map.of("000001", false), 0, 0, 50, 0, 1, createFallback("000001", 10.0), c -> List.of());
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.99, "测试", 80)), snapshot, BacktestConfig.standard(T0, T0));
        assertEquals(0, pm.positionCount(), "涨停价不应买入");
    }

    @Test void testLimitDownBlocksSell() {
        var pm = new BacktestPortfolio(CAPITAL);
        var day1 = dummySnapshot(T0, "000001", 10.0);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 70)), day1, BacktestConfig.standard(T0, T0));
        var day2 = new MarketSnapshot(T0.plusDays(2), Market.CN, Map.of("000001", 9.0), Map.of(), Map.of("000001", false), 0, 0, 50, 0, 1, createFallback("000001", 10.0), c -> List.of());
        pm.apply(List.of(new Order.Exit("000001", ExitReason.STOP_LOSS, "止损")), day2, BacktestConfig.standard(T0, T0), Map.of("000001", 9.0));
        assertTrue(pm.positions().stream().anyMatch(p -> p.code().equals("000001")), "跌停价不应卖出");
    }

    @Test void testPartialReduceRespectsT1() {
        var pm = new BacktestPortfolio(CAPITAL);
        var day = dummySnapshot(T0, "000001", 10.0);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 70)),
            day, BacktestConfig.standard(T0, T0));

        pm.apply(List.of(new Order.Adjust("000001", AdjustType.REDUCE, 1.0, "T+1测试")),
            day, BacktestConfig.standard(T0, T0));
        assertEquals(100, pm.positions().get(0).shares(), 0.001,
            "部分减仓不能绕过 A 股 T+1");
    }

    @Test void testPyramidAddRespectsLimitUp() {
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null,
            new BacktestPortfolio.PyramidParams(1, 0.05, 1, 4, 0.001, 0.20, 0.15, 0.25, 0.03));
        var day1 = dummySnapshot(T0, "000001", 10.0);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80)),
            day1, BacktestConfig.standard(T0, T0));

        var limitUp = new MarketSnapshot(T0.plusDays(1), Market.CN,
            Map.of("000001", 11.0), Map.of(), Map.of("000001", false),
            0, 0, 50, 0, 1, createFallback("000001", 10.0), c -> List.of());
        pm.apply(List.of(new Order.Adjust("000001", AdjustType.ADD, 1.0, "涨停加仓")),
            limitUp, BacktestConfig.standard(T0, T0.plusDays(1)), Map.of("000001", 11.0));
        assertEquals(100, pm.positions().get(0).shares(), 0.001,
            "涨停价不能通过调仓加仓");
    }

    @Test void cashBufferCapsSameDayBuys() {
        var codes = List.of("600001", "600002", "600003", "600004", "600005");
        var prices = new LinkedHashMap<String, Double>();
        for (var c : codes) prices.put(c, 18.0);
        var snap = new MarketSnapshot(T0, Market.CN, prices, Map.of(), Map.of(),
            0, 0, 50, 0, 1, null, c -> List.of());
        var orders = new ArrayList<Order>();
        for (var c : codes) orders.add(new Order.Enter(c, c, 0, 18.0, "测试", 75, 1));

        double cap = 10_000;
        var buffered = new BacktestPortfolio(cap, 0.20, 0.15, false, new DefaultBroker(0, 0, 0));
        buffered.apply(orders, snap, new BacktestConfig(T0, T0, cap, "000905", 0));
        assertEquals(4, buffered.positionCount(), "15% 现金缓冲应挡住第 5 笔买入");
        assertEquals(2_800, buffered.availableCash(), 0.01);

        var unconstrained = new BacktestPortfolio(cap, 0.20, 0.0, false, new DefaultBroker(0, 0, 0));
        unconstrained.apply(orders, snap, new BacktestConfig(T0, T0, cap, "000905", 0));
        assertEquals(5, unconstrained.positionCount());
        assertEquals(1_000, unconstrained.availableCash(), 0.01);
    }

    @Test void testFeeDeduction() {
        var pm = new BacktestPortfolio(CAPITAL);
        var snapshot = dummySnapshot(T0, "000001", 10.0);
        var config = new BacktestConfig(T0, T0, CAPITAL, "000905", 0);
        // intendedCash 为含费用预算：1000 元@10 不足覆盖 100 股+最低佣金，提高到 1100
        var enter = new Order.Enter("000001", "测试", 1100, 10.0, "买入", 80);
        pm.apply(List.of(enter), snapshot, config);
        assertTrue(pm.todayFees() > 0, "应扣除手续费");
    }

    @Test void corporateBonusKeepsEconomicValue() {
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null);
        var t0 = T0;
        var t1 = T0.plusDays(1);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80)),
            dummySnapshot(t0, "000001", 10.0), BacktestConfig.standard(t0, t1));
        double before = pm.nav();

        var event = new CorporateEventStore.CorporateEvent(t1,
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, "test");
        var access = new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate d, Market m) { return null; }
            @Override public OptionalDouble closingPrice(String c, Market m, LocalDate d) { return OptionalDouble.empty(); }
            @Override public OptionalDouble openPrice(String c, Market m, LocalDate d) { return OptionalDouble.empty(); }
            @Override public OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int ml) { return OptionalDouble.empty(); }
            @Override public List<CorporateEventStore.CorporateEvent> corporateEvents(
                    String c, Market m, LocalDate d) { return t1.equals(d) ? List.of(event) : List.of(); }
        };
        pm.applyCorporateActions(t1, access, Market.CN);
        var pos = pm.positions().get(0);
        assertEquals(200, pos.shares(), 0.001, "1:1 送股应翻倍 100 股底仓");
        assertEquals(1, pm.appliedCorporateEventCount());
        assertTrue(pm.corporateActionCodes().contains("000001"));
        assertEquals(5.0, pos.avgCost(), 0.02, "送股后成本应摊薄（含少量买入费）");

        pm.revalue(dummySnapshot(t1, "000001", 5.0));
        assertEquals(before, pm.nav(), 0.01, "除权日经济价值应守恒");
    }

    @Test void corporateCashDividendAndRightsAreAccounted() {
        var pm = new BacktestPortfolio(CAPITAL, 1.0, 0.0, false, null);
        var t0 = T0;
        var t1 = T0.plusDays(1);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 80)),
            dummySnapshot(t0, "000001", 10.0), BacktestConfig.standard(t0, t1));
        double cashBefore = pm.availableCash();

        var dividend = new CorporateEventStore.CorporateEvent(t1,
            BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "test");
        pm.applyCorporateActions(t1, eventAccess(t1, dividend), Market.CN);
        assertEquals(cashBefore + 100.0, pm.availableCash(), 0.01, "100 股 × 1 元分红");
        pm.applyCorporateActions(t1, eventAccess(t1, dividend), Market.CN);
        assertEquals(cashBefore + 100.0, pm.availableCash(), 0.01, "同一事件不能重复入账");

        var rights = new CorporateEventStore.CorporateEvent(t1.plusDays(1),
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.5"), new BigDecimal("4"), "test");
        pm.applyCorporateActions(t1.plusDays(1), eventAccess(t1.plusDays(1), rights), Market.CN);
        var pos = pm.positions().get(0);
        assertEquals(150, pos.shares(), 0.001, "0.5 配股比例应增加 50 股");
        assertTrue(pm.availableCash() < cashBefore + 100.0, "配股应扣减现金");
    }

    private static MarketDataAccess eventAccess(LocalDate date,
                                                CorporateEventStore.CorporateEvent event) {
        return new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate d, Market m) { return null; }
            @Override public OptionalDouble closingPrice(String c, Market m, LocalDate d) { return OptionalDouble.empty(); }
            @Override public OptionalDouble openPrice(String c, Market m, LocalDate d) { return OptionalDouble.empty(); }
            @Override public OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int ml) { return OptionalDouble.empty(); }
            @Override public List<CorporateEventStore.CorporateEvent> corporateEvents(
                    String c, Market m, LocalDate d) { return date.equals(d) ? List.of(event) : List.of(); }
        };
    }

    @Test void testRevalueUpdatesNav() {
        var pm = new BacktestPortfolio(CAPITAL);
        var day1 = dummySnapshot(T0, "000001", 10.0);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 70)), day1, BacktestConfig.standard(T0, T0));
        var day2 = dummySnapshot(T0.plusDays(1), "000001", 11.0);
        pm.revalue(day2);
        assertTrue(pm.nav() > CAPITAL, "股价上涨后净值应增加");
    }

    private static MarketSnapshot dummySnapshot(LocalDate d, String code, double price) {
        return new MarketSnapshot(d, Market.CN, Map.of(code, price), Map.of(), Map.of(code, false), 0, 0, 50, 0, 1, createFallback(code, price), c -> List.of());
    }

    private static MarketDataAccess createFallback(String code, double prevClose) {
        return new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate date, Market market) { return null; }
            @Override public OptionalDouble closingPrice(String c, Market m, LocalDate d) { return code.equals(c) ? OptionalDouble.of(prevClose) : OptionalDouble.empty(); }
            @Override public OptionalDouble openPrice(String c, Market m, LocalDate d) { return OptionalDouble.of(prevClose); }
            @Override public OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int ml) { return closingPrice(c, m, d); }
        };
    }
}
