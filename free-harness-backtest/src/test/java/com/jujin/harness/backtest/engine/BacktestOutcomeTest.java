package com.jujin.harness.backtest.engine;

import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.*;

/** B2：风控提前终止的实际观察区间、停止原因与跨入口一致的停止策略。 */
class BacktestOutcomeTest {

    @BeforeAll
    static void sandbox(@TempDir Path tmp) {
        System.setProperty("harness.data.dir", tmp.toString());
    }

    @AfterAll
    static void unsandbox() {
        System.clearProperty("harness.data.dir");
    }

    @Test
    void nullEventBusStillStopsAndReportsObservedRange() {
        var start = LocalDate.of(2026, 1, 5);
        var first = run(start, LocalDate.of(2026, 2, 27));
        var second = run(start, LocalDate.of(2026, 4, 30));

        assertFalse(first.outcome().completed(), "无 EventBus 的入口也必须执行回撤守护");
        assertTrue(first.outcome().stopReason().contains("drawdown"), first.outcome().stopReason());
        assertTrue(first.outcome().observedEnd().isBefore(first.outcome().requestedEnd()));
        assertFalse(first.outcome().openPositionsAtStop().isEmpty(), "停止时应保留持仓快照");
        assertTrue(first.corporateActionCoverage().sourceAvailable(),
            "结果应披露公司行动事件源可用性");
        assertEquals(1, first.corporateActionCoverage().emptyPositions(),
            "已同步但无事件应区别于未知/错误");
        var roles = (Map<?, ?>) first.toJson().get("benchmarkRoles");
        assertEquals("SH000905", roles.get("performance"), "绩效基准应写入角色说明");
        assertNull(roles.get("snapshot"), "未提供快照指数的轻量实现允许为空");
        assertTrue(first.outcome().completionRatio() < 1.0);

        // 请求截止日不同、实际观察期相同 → 指标必须一致，不能按请求区间年化
        assertEquals(first.outcome().observedEnd(), second.outcome().observedEnd());
        assertEquals(first.outcome().observedStart(), second.outcome().observedStart());
        assertEquals(first.metrics().totalReturn(), second.metrics().totalReturn(), 1e-12);
        assertEquals(first.metrics().annualizedReturn(), second.metrics().annualizedReturn(), 1e-12);
        assertEquals(first.metrics().maxDrawdown(), second.metrics().maxDrawdown(), 1e-12);
    }

    @Test
    void customDrawdownThresholdStopsEarlier() {
        var start = LocalDate.of(2026, 1, 5);
        var end = LocalDate.of(2026, 2, 27);
        var defaultRun = run(start, end, 0.50);
        var strictRun = run(start, end, 0.20);
        assertFalse(strictRun.outcome().completed());
        assertTrue(strictRun.outcome().stopReason().contains("20%"),
            strictRun.outcome().stopReason());
        assertTrue(strictRun.outcome().observedEnd().isBefore(defaultRun.outcome().observedEnd()),
            "更低的回撤阈值应更早停止");
        assertEquals(0.20, strictRun.config().maxDrawdownPct(), 1e-9);
    }

    private static BacktestResult run(LocalDate start, LocalDate end) {
        return run(start, end, 0.50);
    }

    private static BacktestResult run(LocalDate start, LocalDate end, double maxDrawdownPct) {
        var config = new BacktestConfig(start, end, 1_000_000, "000905", 0, maxDrawdownPct);
        var market = new FallingMarket(start);
        // 关闭止损/减半/加仓，让组合只受管道级 50% 回撤守护约束
        var pyramid = new BacktestPortfolio.PyramidParams(
            1, 10.0, 1, 0, 0.001, 10.0, 10.0, 10.0, 10.0, 0);
        var portfolio = new BacktestPortfolio(config.initialCapital(), 1.0, 0.0,
            false, new DefaultBroker(0, 0, 0), pyramid);
        var provider = new SignalProvider() {
            @Override
            public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                        List<Position> holdings, double availableCash) {
                if (date.equals(start) && holdings.isEmpty()) {
                    return List.of(new Order.Enter("000001", "下跌股", 0,
                        snapshot.price("000001"), "测试", 75, 1_000));
                }
                return List.of();
            }
        };
        return new BacktestEngine().runPipelined(config, provider, market, portfolio, null);
    }

    /** 每个交易日收盘价按 8% 下跌，最终触发 50% 回撤。 */
    private static final class FallingMarket implements MarketDataAccess {
        private final LocalDate base;

        FallingMarket(LocalDate base) { this.base = base; }

        private double price(LocalDate date) {
            long i = Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(base, date));
            return 10.0 * Math.pow(0.92, i);
        }

        @Override
        public MarketSnapshot snapshot(LocalDate date, Market market) {
            double p = price(date);
            return new MarketSnapshot(date, Market.CN,
                Map.of("000001", p), Map.of(), Map.of("000001", false),
                0.0, 0.0, 50, 0.0, 1, this, c -> List.of());
        }

        @Override
        public OptionalDouble closingPrice(String code, Market market, LocalDate date) {
            return OptionalDouble.of(price(date));
        }

        @Override
        public OptionalDouble openPrice(String code, Market market, LocalDate date) {
            return OptionalDouble.of(price(date));
        }

        @Override
        public OptionalDouble lastAvailablePrice(String code, Market market,
                                                 LocalDate date, int maxLookback) {
            return OptionalDouble.of(price(date));
        }

        @Override
        public OptionalDouble benchmarkClose(String prefixedCode, LocalDate date) {
            return OptionalDouble.of(1.0);
        }

        @Override
        public com.jujin.harness.market.store.CorporateEventStore.Coverage corporateEventCoverage(
                String code, Market market) {
            return new com.jujin.harness.market.store.CorporateEventStore.Coverage(
                com.jujin.harness.market.store.CorporateEventStore.CoverageStatus.EMPTY,
                0, "test", "");
        }
    }
}
