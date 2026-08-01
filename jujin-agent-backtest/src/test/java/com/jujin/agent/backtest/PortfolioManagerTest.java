package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.*;
import com.jujin.agent.data.Market;
import com.jujin.agent.strategy.StrategyDef;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class PortfolioManagerTest {

    private static final LocalDate T0 = LocalDate.of(2026, 6, 1);
    private static final double CAPITAL = 1_000_000;

    @Test void testInitialState() {
        var pm = new PortfolioManager(CAPITAL);
        assertEquals(CAPITAL, pm.availableCash(), 0.01);
        assertEquals(CAPITAL, pm.nav(), 0.01);
        assertTrue(pm.positions().isEmpty());
    }

    @Test void testBuyThenSell() {
        var pm = new PortfolioManager(CAPITAL);
        var snapshot = dummySnapshot(T0, "000001", 10.0);
        var enter = new Order.Enter("000001", "平安银行", 0, 10.0, "测试买入", 80);
        pm.apply(List.of(enter), snapshot, BacktestConfig.standard(T0, T0));
        assertEquals(1, pm.positionCount());
        var pos = pm.positions().get(0);
        assertEquals(0, pos.shares() % 100, "A股买入必须为 100 股整数倍");
    }

    @Test void testSellInBoardLots() {
        var pm = new PortfolioManager(CAPITAL);
        var day1 = dummySnapshot(T0, "000001", 10.0);
        var day2 = dummySnapshot(T0.plusDays(2), "000001", 12.0);
        var config = BacktestConfig.standard(T0, T0.plusDays(2));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 70)), day1, config);
        pm.apply(List.of(new Order.Exit("000001", ExitReason.TAKE_PROFIT, "止盈")), day2, config, Map.of("000001", 12.0));
        assertTrue(pm.positions().isEmpty(), "整手清仓后不应残留持仓");
        assertTrue(pm.availableCash() > 0);
    }

    @Test void testBuySkippedWhenLessThanOneLot() {
        var pm = new PortfolioManager(CAPITAL);
        // 200 万/股, 100 万预算买不起 1 手 → 应跳过
        var snapshot = dummySnapshot(T0, "000001", 2_000_000.0);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 2_000_000.0, "买入", 80)), snapshot,
            BacktestConfig.standard(T0, T0));
        assertEquals(0, pm.positionCount(), "不足 1 手不应买入");
    }

    @Test void testExitWithProfitTracking() {
        var pm = new PortfolioManager(CAPITAL);
        var day1 = dummySnapshot(T0, "000001", 10.0);
        var day2 = dummySnapshot(T0.plusDays(2), "000001", 12.0);
        var config = BacktestConfig.standard(T0, T0.plusDays(2));
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 70)), day1, config);
        pm.apply(List.of(new Order.Exit("000001", ExitReason.TAKE_PROFIT, "止盈")), day2, config, Map.of("000001", 12.0));
        assertEquals(1, pm.totalExits());
        assertEquals(1, pm.winningTrades());
    }

    @Test void testLimitUpBlocksBuy() {
        var pm = new PortfolioManager(CAPITAL);
        var snapshot = new MarketSnapshot(T0, Market.CN, Map.of("000001", 11.0), Map.of(), Map.of("000001", false), 0, 0, 50, 0, 1, createFallback("000001", 10.0), c -> List.of());
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.99, "测试", 80)), snapshot, BacktestConfig.standard(T0, T0));
        assertEquals(0, pm.positionCount(), "涨停价不应买入");
    }

    @Test void testLimitDownBlocksSell() {
        var pm = new PortfolioManager(CAPITAL);
        var day1 = dummySnapshot(T0, "000001", 10.0);
        pm.apply(List.of(new Order.Enter("000001", "测试", 0, 10.0, "买入", 70)), day1, BacktestConfig.standard(T0, T0));
        var day2 = new MarketSnapshot(T0.plusDays(2), Market.CN, Map.of("000001", 9.0), Map.of(), Map.of("000001", false), 0, 0, 50, 0, 1, createFallback("000001", 10.0), c -> List.of());
        pm.apply(List.of(new Order.Exit("000001", ExitReason.STOP_LOSS, "止损")), day2, BacktestConfig.standard(T0, T0), Map.of("000001", 9.0));
        assertTrue(pm.positions().stream().anyMatch(p -> p.code().equals("000001")), "跌停价不应卖出");
    }

    @Test void testFeeDeduction() {
        var pm = new PortfolioManager(CAPITAL);
        var snapshot = dummySnapshot(T0, "000001", 10.0);
        var config = new BacktestConfig(T0, T0, CAPITAL, "000905", 0);
        var enter = new Order.Enter("000001", "测试", 1000, 10.0, "买入", 80);
        pm.apply(List.of(enter), snapshot, config);
        assertTrue(pm.todayFees() > 0, "应扣除手续费");
    }

    @Test void testRevalueUpdatesNav() {
        var pm = new PortfolioManager(CAPITAL);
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
