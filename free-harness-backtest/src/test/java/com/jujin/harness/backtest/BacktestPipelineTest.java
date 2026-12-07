package com.jujin.harness.backtest;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.engine.BacktestPipeline;
import com.jujin.harness.backtest.engine.SignalProvider;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.Market;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * BacktestPipeline 回归测试 — 历史记录隔离、缺价订单作废。
 */
class BacktestPipelineTest {

    /**
     * 沙箱：BacktestLog 写 DataLayout.logsDir()——不设沙箱会写真实 ~/.free-harness/logs
     * （A11：测试污染真实日志目录）。类级 before/after 保证本类全部用例隔离。
     */
    @org.junit.jupiter.api.BeforeAll
    static void sandbox(@org.junit.jupiter.api.io.TempDir Path tmp) {
        System.setProperty("harness.data.dir", tmp.toString());
    }

    @org.junit.jupiter.api.AfterAll
    static void unsandbox() {
        System.clearProperty("harness.data.dir");
    }

    @Test
    void recordedPositionsAreNotPollutedByLaterRevalues() {
        var start = LocalDate.of(2026, 1, 5);
        var end = LocalDate.of(2026, 1, 7);
        var config = new BacktestConfig(start, end, 1_000_000, "000905", 0);
        var engine = new BacktestEngine();
        var market = new ScriptedMarket(10.0, 10.0, 12.0, 12.0, 15.0);
        var portfolio = new BacktestPortfolio(config.initialCapital());

        // 第 1 天买入，之后不再交易
        var provider = new SignalProvider() {
            @Override
            public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                        List<Position> holdings, double availableCash) {
                if (holdings.isEmpty() && availableCash > 10_000) {
                    return List.of(new Order.Enter("000001", "测试股", 0,
                        snapshot.price("000001"), "测试", 75));
                }
                return List.of();
            }
        };

        var result = engine.runPipelined(config, provider, market, portfolio, null);

        assertFalse(result.records().isEmpty());
        // 找到第一个有持仓的记录（第 2 天，按 10.0 开盘买入，当日收盘 12.0）
        var firstHolding = result.records().stream()
            .filter(r -> !r.positions().isEmpty())
            .findFirst().orElseThrow();
        var pos = firstHolding.positions().get(0);
        assertEquals(12.0, pos.currentPrice(), 0.001, "记录时应保存当日重估价");

        // 最后一日的持仓价格是 15.0，历史记录不得被后续重估污染
        assertEquals(15.0, result.records().get(result.records().size() - 1)
            .positions().get(0).currentPrice(), 0.001);
        assertEquals(12.0, firstHolding.positions().get(0).currentPrice(), 0.001);
    }

    @Test
    void fillRecordUsesActualOpenPriceAndSignalDate() {
        var start = LocalDate.of(2026, 1, 5);
        var end = LocalDate.of(2026, 1, 8);
        var config = new BacktestConfig(start, end, 1_000_000, "000905", 0);
        var engine = new BacktestEngine();
        // 信号日收盘 10.0，次日开盘 10.5：流水必须记 10.5，而不是信号价 10.0
        var market = new ScriptedMarket(10.0, 10.5, 10.5, 10.5, 10.5);
        var portfolio = new BacktestPortfolio(config.initialCapital(), 1.0, 0.0,
            false, new DefaultBroker(0, 0, 0));

        var provider = new SignalProvider() {
            @Override
            public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                        List<Position> holdings, double availableCash) {
                if (date.equals(start) && holdings.isEmpty()) {
                    return List.of(new Order.Enter("000001", "测试股", 0,
                        snapshot.price("000001"), "测试", 75));
                }
                return List.of();
            }
        };

        var result = engine.runPipelined(config, provider, market, portfolio, null);
        var fillDay = result.records().stream()
            .filter(r -> !r.fills().isEmpty())
            .findFirst().orElseThrow();

        assertEquals(start.plusDays(1), fillDay.date());
        var fill = fillDay.fills().get(0);
        assertEquals(start, fill.signalDate(), "信号日期必须保留");
        assertEquals(fillDay.date(), fill.fillDate());
        assertEquals(100, fill.shares(), 0.001);
        assertEquals(10.5, fill.price(), 0.0001, "实际成交价应为次日开盘价");
        assertEquals(1050.0, fill.amount(), 0.0001);
        assertFalse(fill.orderId().isBlank(), "成交流水必须带原订单标识");
        assertEquals(java.time.LocalDateTime.of(2026, 1, 6, 9, 30), fill.fillTime());

        // 对外 JSON 的 orders 也必须来自成交，而不是原订单
        var jsonOrder = (java.util.Map<?, ?>) ((java.util.List<?>) fillDay.toJson()
            .get("orders")).get(0);
        assertEquals(100, ((Number) jsonOrder.get("shares")).intValue());
        assertEquals(10.5, ((Number) jsonOrder.get("price")).doubleValue(), 0.0001);
        assertEquals("2026-01-05", jsonOrder.get("signalDate"));
        assertEquals("2026-01-06", jsonOrder.get("fillDate"));
    }

    @Test
    void fillTimeUsesMinuteSourceWhenAvailable() {
        var start = LocalDate.of(2026, 1, 5);
        var end = LocalDate.of(2026, 1, 8);
        var config = new BacktestConfig(start, end, 1_000_000, "000905", 0);
        var engine = new BacktestEngine();
        var market = new ScriptedMarket(10.0, 10.5, 10.5, 10.5, 10.5) {
            @Override
            public com.jujin.harness.backtest.execution.MarketDataAccess.FillTime fillTime(
                    String code, LocalDate date) {
                return new com.jujin.harness.backtest.execution.MarketDataAccess.FillTime(
                    date.atTime(9, 31), "MINUTE_M1");
            }
        };
        var portfolio = new BacktestPortfolio(config.initialCapital(), 1.0, 0.0,
            false, new DefaultBroker(0, 0, 0));
        var provider = new SignalProvider() {
            @Override
            public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                        List<Position> holdings, double availableCash) {
                if (date.equals(start) && holdings.isEmpty()) {
                    return List.of(new Order.Enter("000001", "测试股", 0,
                        snapshot.price("000001"), "测试", 75));
                }
                return List.of();
            }
        };
        var result = engine.runPipelined(config, provider, market, portfolio, null);
        var fill = result.records().stream().filter(r -> !r.fills().isEmpty())
            .findFirst().orElseThrow().fills().get(0);
        assertEquals("MINUTE_M1", fill.fillTimeSource());
        assertEquals(java.time.LocalDateTime.of(2026, 1, 6, 9, 31), fill.fillTime());
    }

    @Test
    void ordersWithoutFillPriceAreDroppedNotFilledAtClose() {
        var start = LocalDate.of(2026, 1, 5);
        var end = LocalDate.of(2026, 1, 7);
        var config = new BacktestConfig(start, end, 1_000_000, "000905", 0);
        var engine = new BacktestEngine();
        // 000002 无开盘价（数据缺失）
        var market = new ScriptedMarket(10.0, 10.0, 12.0, 12.0, 15.0) {
            @Override
            public OptionalDouble openPrice(String code, Market market, LocalDate date) {
                if ("000002".equals(code)) return OptionalDouble.empty();
                return super.openPrice(code, market, date);
            }
        };
        var portfolio = new BacktestPortfolio(config.initialCapital());

        var provider = new SignalProvider() {
            @Override
            public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                        List<Position> holdings, double availableCash) {
                if (date.equals(start) && availableCash > 10_000) {
                    return List.of(new Order.Enter("000002", "缺价股", 0,
                        snapshot.price("000002"), "测试", 75));
                }
                return List.of();
            }
        };

        var result = engine.runPipelined(config, provider, market, portfolio, null);

        boolean anyHolding = result.records().stream()
            .anyMatch(r -> !r.positions().isEmpty());
        assertFalse(anyHolding, "开盘价缺失的订单应作废，不得按收盘价幽灵成交");
    }

    @Test
    void daysWithoutFillsDoNotRepeatPreviousOrders() {
        var start = LocalDate.of(2026, 1, 5);
        var end = LocalDate.of(2026, 1, 7);
        var config = new BacktestConfig(start, end, 1_000_000, "000905", 0);
        var engine = new BacktestEngine();
        // 全程平盘: 入场后无浮盈, 不触发盈利加仓, 成交日后应当没有任何订单
        var market = new ScriptedMarket(10.0, 10.0, 10.0, 10.0, 10.0);
        var portfolio = new BacktestPortfolio(config.initialCapital());

        var provider = new SignalProvider() {
            @Override
            public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                        List<Position> holdings, double availableCash) {
                if (holdings.isEmpty() && availableCash > 10_000) {
                    return List.of(new Order.Enter("000001", "测试股", 0,
                        snapshot.price("000001"), "测试", 75));
                }
                return List.of();
            }
        };

        var result = engine.runPipelined(config, provider, market, portfolio, null);

        // 找到首个有订单的记录(成交日), 之后无成交的日子订单与费用必须为空
        int fillIdx = -1;
        for (int i = 0; i < result.records().size(); i++) {
            if (!result.records().get(i).orders().isEmpty()) { fillIdx = i; break; }
        }
        assertTrue(fillIdx >= 0, "应有成交日");
        for (int i = fillIdx + 1; i < result.records().size(); i++) {
            var r = result.records().get(i);
            assertTrue(r.orders().isEmpty(), r.date() + " 无成交日不应重复前一日订单");
            assertEquals(0.0, r.fees(), r.date() + " 无成交日费用应为0");
        }
    }

    @Test
    void warmupDoesNotCreatePositionsBeforeFormalPeriod() {
        var start = LocalDate.of(2026, 1, 5);
        var end = LocalDate.of(2026, 1, 8);
        var config = new BacktestConfig(start, end, 1_000_000, "000905", 2);
        var engine = new BacktestEngine();
        var market = new ScriptedMarket(10.0, 10.0, 12.0, 12.0, 15.0);
        var portfolio = new BacktestPortfolio(config.initialCapital());
        var provider = new SignalProvider() {
            @Override
            public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                        List<Position> holdings, double availableCash) {
                return holdings.isEmpty()
                    ? List.of(new Order.Enter("000001", "测试股", 0,
                        snapshot.price("000001"), "测试", 75))
                    : List.of();
            }
        };

        var result = engine.runPipelined(config, provider, market, portfolio, null);
        assertEquals(LocalDate.of(2026, 1, 7), result.records().get(0).date());
        assertTrue(result.records().get(0).positions().isEmpty(),
            "预热期间生成的信号不能带入正式区间持仓");
    }

    /** 固定脚本行情：day1 close, day2 open/close, day3 open/close。 */
    private static class ScriptedMarket implements MarketDataAccess {
        private final double[] closeByIndex = new double[3];
        private final double[] openByIndex = new double[3];
        private final LocalDate day0;

        ScriptedMarket(double d1Close, double d2Open, double d2Close,
                       double d3Open, double d3Close) {
            day0 = LocalDate.of(2026, 1, 5);
            closeByIndex[0] = d1Close; closeByIndex[1] = d2Close; closeByIndex[2] = d3Close;
            openByIndex[0] = d1Close;  openByIndex[1] = d2Open;  openByIndex[2] = d3Open;
        }

        private int idx(LocalDate date) {
            return (int) java.time.temporal.ChronoUnit.DAYS.between(day0, date);
        }

        @Override
        public MarketSnapshot snapshot(LocalDate date, Market market) {
            int i = Math.max(0, Math.min(2, idx(date)));
            return new MarketSnapshot(date, Market.CN,
                Map.of("000001", closeByIndex[i], "000002", closeByIndex[i]),
                Map.of(), Map.of("000001", false, "000002", false),
                0.0, 0.0, 60, 0.0, 2, this, c -> List.of());
        }

        @Override
        public OptionalDouble closingPrice(String code, Market market, LocalDate date) {
            int i = idx(date);
            if (i < 0 || i > 2) return OptionalDouble.empty();
            return OptionalDouble.of(closeByIndex[i]);
        }

        @Override
        public OptionalDouble openPrice(String code, Market market, LocalDate date) {
            int i = idx(date);
            if (i < 0 || i > 2) return OptionalDouble.empty();
            return OptionalDouble.of(openByIndex[i]);
        }

        @Override
        public OptionalDouble lastAvailablePrice(String code, Market market,
                                                 LocalDate date, int maxLookback) {
            return closingPrice(code, market, date);
        }

        @Override
        public OptionalDouble benchmarkClose(String prefixedCode, LocalDate date) {
            return OptionalDouble.of(1.0);
        }
    }
}
