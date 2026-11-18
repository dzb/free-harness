package com.jujin.harness.backtest;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.engine.SignalProvider;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

import com.jujin.harness.market.Market;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * BacktestEngine 行为测试 — 验证主循环、记录生成、指标计算。
 */
class BacktestEngineTest {

    @Test
    void testRunWithSimpleSignal() {
        var start = LocalDate.of(2026, 1, 1);
        var end = LocalDate.of(2026, 1, 15);
        var config = new BacktestConfig(start, end, 1_000_000, "000905", 0);

        var engine = new BacktestEngine();
        var market = new FixedPriceMarket();
        var portfolio = new BacktestPortfolio(config.initialCapital());

        // 简单信号：每天买入一只固定股票
        var provider = new SignalProvider() {
            @Override
            public List<com.jujin.harness.backtest.execution.Order> evaluate(
                    LocalDate date, MarketSnapshot snapshot,
                    List<Position> holdings, double availableCash) {
                if (holdings.isEmpty() && availableCash > 10000) {
                    double price = snapshot.price("000001");
                    if (price > 0) {
                        return List.of(new com.jujin.harness.backtest.execution.Order.Enter(
                            "000001", "测试股", 0, price, "测试", 75));
                    }
                }
                return List.of();
            }
        };

        var result = engine.runPipelined(config, provider, market, portfolio, null);

        assertNotNull(result);
        assertEquals("custom", result.strategyId()); // custom provider
        assertFalse(result.records().isEmpty());
        assertTrue(result.metrics().totalPeriods() > 0);

        // 应该有至少一次入场
        long enterCount = result.records().stream()
            .flatMap(r -> r.orders().stream())
            .filter(o -> o instanceof com.jujin.harness.backtest.execution.Order.Enter)
            .count();
        assertTrue(enterCount >= 1, "should have at least 1 enter order");
    }

    @Test
    void testBenchmarkNav() {
        var config = BacktestConfig.standard(
            LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 10));
        var engine = new BacktestEngine();
        var market = new FixedPriceMarket();
        var portfolio = new BacktestPortfolio(config.initialCapital());

        // 空信号（不交易）
        var provider = new SignalProvider() {
            @Override
            public List<com.jujin.harness.backtest.execution.Order> evaluate(
                    LocalDate date, MarketSnapshot snapshot,
                    List<Position> holdings, double availableCash) {
                return List.of();
            }
        };

        var result = engine.runPipelined(config, provider, market, portfolio, null);
        var metrics = result.metrics();

        // NAV should equal initial capital (no trades) — standard config uses 1.0 归一化资金
        assertEquals(config.initialCapital(),
            result.records().get(result.records().size()-1).nav(), 0.001);
    }

    // ── 辅助：固定价格的市场实现（纯内存，无需 KLineStore） ──

    private static class FixedPriceMarket implements MarketDataAccess {
        private final Map<LocalDate, Double> benchPrices = new HashMap<>();

        FixedPriceMarket() {
            double p = 5000;
            for (int i = 0; i < 365; i++) {
                var d = LocalDate.of(2025, 1, 1).plusDays(i);
                // 模拟温和上涨
                p *= (1 + (Math.random() - 0.48) * 0.02);
                benchPrices.put(d, p);
            }
        }

        @Override
        public MarketSnapshot snapshot(LocalDate date, Market market) {
            double benchPrice = benchPrices.getOrDefault(date, 5000.0);
            return new MarketSnapshot(date, Market.CN,
                Map.of("000001", 10.0, "000002", 20.0, "600519", 150.0),
                Map.of(), Map.of("000001", false, "000002", false, "600519", false),
                0.01, 0.20, 60, 0.05, 2, this, c -> List.of("测试板块"));
        }

        @Override
        public OptionalDouble closingPrice(String code, Market market, LocalDate date) {
            if (code.equals("000905")) {
                return OptionalDouble.of(benchPrices.getOrDefault(date, 5000.0));
            }
            return switch (code) {
                case "000001" -> OptionalDouble.of(10.0);
                case "000002" -> OptionalDouble.of(20.0);
                case "600519" -> OptionalDouble.of(150.0);
                default -> OptionalDouble.empty();
            };
        }

        @Override
        public OptionalDouble openPrice(String code, Market market, LocalDate date) {
            return closingPrice(code, market, date);
        }

        @Override
        public OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback) {
            return closingPrice(code, market, date);
        }

        @Override
        public OptionalDouble benchmarkClose(String prefixedCode, LocalDate date) {
            if (prefixedCode.equals("SH000905") || prefixedCode.equals("000905")) {
                return OptionalDouble.of(benchPrices.getOrDefault(date, 5000.0));
            }
            return OptionalDouble.empty();
        }
    }
}
