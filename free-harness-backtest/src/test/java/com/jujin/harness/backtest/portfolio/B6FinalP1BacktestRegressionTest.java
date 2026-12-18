package com.jujin.harness.backtest.portfolio;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.engine.BacktestPipeline;
import com.jujin.harness.backtest.engine.SignalProvider;
import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Fill;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 最新 P1 独立回归（backtest 侧）：realized/cycle 归因、REDUCE 部分/清仓/净额拒绝、ST 多板块。 */
class B6FinalP1BacktestRegressionTest {

    private static final String CODE = "600001";
    private static final LocalDate D0 = LocalDate.of(2025, 3, 10);
    private static final LocalDate D1 = D0.plusDays(1);
    private static final LocalDate D2 = D0.plusDays(2);

    private static MarketDataAccess volumeFallback(double volume) {
        return new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate d, Market m) { return null; }
            @Override public OptionalDouble closingPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.of(10.0);
            }
            @Override public OptionalDouble openPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.of(10.0);
            }
            @Override public OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int l) {
                return OptionalDouble.of(10.0);
            }
            @Override public double volume(String c, Market m, LocalDate d) { return volume; }
        };
    }

    private static MarketSnapshot snap(LocalDate d, double price, MarketDataAccess fb) {
        return new MarketSnapshot(d, Market.CN, Map.of(CODE, price), Map.of(),
            Map.of(CODE, false), 0, 0, 50, 0, 1, fb, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
    }

    private static MarketSnapshot snapNoFallback(LocalDate d, double price) {
        return new MarketSnapshot(d, Market.CN, Map.of(CODE, price), Map.of(),
            Map.of(CODE, false), 0, 0, 50, 0, 1, null, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
    }

    private static BacktestConfig cfg() {
        return new BacktestConfig(D0, D2, 100_000, "SH000905", 0);
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    // ── 3) realizedPnlByCode 跨两轮累计 + Engine attribution 对账 ──

    @Test
    void realizedPnlAccumulatesAcrossCyclesAndEngineAttributionReconciles() throws Exception {
        LocalDate start = LocalDate.of(2025, 3, 3);
        while (!TradingCalendar.isTradingDay(start, Market.CN)) start = start.plusDays(1);
        var days = new ArrayList<LocalDate>();
        for (LocalDate d = start; days.size() < 5; d = d.plusDays(1)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) days.add(d);
        }
        // 第 1/3 日（第 2/4 个交易日）开盘价 10/10，第 3/5 日（第 3/5 个交易日）12/12：
        // 信号日 0 买 → 日 1 成交 10；信号日 1 卖 → 日 2 成交 12；信号日 2 买 → 日 3 成交 10；
        // 信号日 3 卖 → 日 4 成交 12。两轮各 +200。
        Map<LocalDate, Double> prices = Map.of(
            days.get(0), 10.0, days.get(1), 10.0, days.get(2), 12.0,
            days.get(3), 10.0, days.get(4), 12.0);
        MarketDataAccess market = new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate d, Market m) {
                return new MarketSnapshot(d, Market.CN,
                    Map.of(CODE, prices.getOrDefault(d, 10.0)), Map.of(),
                    Map.of(CODE, false), 0, 0, 50, 0, 1, this, c -> List.of(),
                    MarketSnapshot.PHASE_FULL);
            }
            @Override public OptionalDouble closingPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.of(prices.getOrDefault(d, 10.0));
            }
            @Override public OptionalDouble openPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.of(prices.getOrDefault(d, 10.0));
            }
            @Override public OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int l) {
                return OptionalDouble.of(prices.getOrDefault(d, 10.0));
            }
            @Override public OptionalDouble benchmarkClose(String prefixed, LocalDate d) {
                return OptionalDouble.of(100.0);
            }
            @Override public String snapshotBenchmarkCode() { return "SH000905"; }
        };
        SignalProvider provider = new SignalProvider() {
            @Override public String strategyId() { return "cycle-test"; }
            @Override public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                                  List<Position> holdings, double availableCash) {
                int i = days.indexOf(date);
                if (i == 0 || i == 2) {
                    return List.of(new Order.Enter(CODE, "甲", 0, prices.get(date), "买入", 80, 1));
                }
                if ((i == 1 || i == 3) && !holdings.isEmpty()) {
                    return List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "止盈"));
                }
                return List.of();
            }
        };
        // 关闭金字塔加仓/止损触发，避免额外风险单干扰两轮周期。
        var pyramid = new BacktestPortfolio.PyramidParams(
            1, 1.0, 1, 0, 1.0, 1.0, 1.0, 1.0, 0.0, 0.0);
        var portfolio = new BacktestPortfolio(100_000, 1.0, 0.0, false,
            DefaultBroker.standard(), pyramid);
        var config = new BacktestConfig(days.get(0), days.get(4), 100_000, "SH000905", 0);
        var result = new BacktestEngine().runPipelined(config, provider, market, portfolio, null);

        assertEquals(2, portfolio.totalExits(), "两轮清仓应累计 totalExits=2");
        assertEquals(2, portfolio.winningTrades(), "两轮均盈利应累计 winningTrades=2");
        double realized = portfolio.realizedPnlByCode().getOrDefault(CODE, 0.0);
        assertEquals(400.0, realized, 1e-6, "同代码两轮各 +200 应累计为 400");
        assertTrue(portfolio.positions().isEmpty(), "结束时无持仓");
        assertTrue(((Map<?, ?>) field(portfolio, "positionCyclePnl")).isEmpty(),
            "清仓后 positionCyclePnl 应移除当前周期");

        var attribution = result.attribution();
        assertEquals(400.0, attribution.realizedTotal(), 1e-6,
            "BacktestEngine 归因 realizedTotal 应跨两轮累计 400");
        assertEquals(0.0, attribution.unrealizedTotal(), 1e-9);
        var entry = attribution.byCode().stream().filter(e -> e.code().equals(CODE))
            .findFirst().orElseThrow();
        assertEquals(400.0, entry.realized(), 1e-6);
        assertTrue(Math.abs(attribution.unexplained()) < 0.02,
            "归因残差应接近 0: " + attribution.unexplained()
                + " (net=" + attribution.netPnl() + ", fees=" + attribution.feesTotal() + ")");
        double expectedNet = 400.0 - attribution.feesTotal();
        assertEquals(expectedNet, attribution.netPnl(), 0.02);
    }

    @Test
    void partialExitDoesNotClearCyclePnlUntilFullClose() throws Exception {
        // 三轮/两周期：第一轮部分 +100、部分 -100、清仓 -100 → cycle=-100 不获胜；
        // 第二轮 +100 → 清仓 cycle=+100 获胜；证明部分卖出不清 cycle、清仓后重置。
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm.apply(List.of(new Order.Enter(CODE, "甲", 0, 10.0, "买", 80, 3)),
            snap(D0, 10.0, volumeFallback(3000)), cfg());
        assertEquals(300, pm.positions().get(0).shares(), 1e-9);

        pm.beginDay();
        pm.apply(List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "部分1")),
            snap(D1, 11.0, volumeFallback(1000)), cfg());
        assertEquals(200, pm.positions().get(0).shares(), 1e-9);
        assertEquals(0, pm.totalExits());
        assertEquals(0, pm.winningTrades());

        pm.beginDay();
        pm.apply(List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "部分2")),
            snap(D2, 9.1, volumeFallback(1000)), cfg());
        assertEquals(100, pm.positions().get(0).shares(), 1e-9);

        pm.beginDay();
        pm.apply(List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "清仓")),
            snap(D2.plusDays(1), 9.1, volumeFallback(5000)), cfg());
        assertTrue(pm.positions().isEmpty());
        assertEquals(1, pm.totalExits(), "第一轮清仓 totalExits=1");
        assertEquals(0, pm.winningTrades(),
            "第一轮 cyclePnl=-100（+100-100-100）不得计为获胜，即使首个部分退出盈利");

        // 第二轮：新周期重置 cyclePnl，+100 清仓获胜。
        LocalDate d3 = D0.plusDays(3);
        pm.beginDay();
        pm.apply(List.of(new Order.Enter(CODE, "甲", 0, 10.0, "买", 80, 1)),
            snap(d3, 10.0, volumeFallback(3000)), cfg());
        pm.beginDay();
        pm.apply(List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "清仓2")),
            snap(d3.plusDays(1), 11.0, volumeFallback(5000)), cfg());
        assertEquals(2, pm.totalExits());
        assertEquals(1, pm.winningTrades(), "第二轮周期 +100 应获胜，cycle 已重置");
        @SuppressWarnings("unchecked")
        Map<String, Double> cycles = (Map<String, Double>) field(pm, "positionCyclePnl");
        assertTrue(cycles.isEmpty(), "清仓后 cycle 记录应清空");
    }

    // ── 4) REDUCE：部分成交 / 清仓 / 净额<0 ────────────────────

    @Test
    void reducePartialFillLeavesReducedHalfUnmarkedAndNextRiskContinues() throws Exception {
        var pyramid = new BacktestPortfolio.PyramidParams(
            1, 0.50, 1, 3, 0.001, 0.20, 0.10, 0.20, 0.0, 0.0);
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false,
            DefaultBroker.standard(), pyramid);
        // 建仓 1000 股 @10（volume 足够，参与率不限到 target）。
        pm.apply(List.of(new Order.Enter(CODE, "甲", 0, 10.0, "买", 80, 10)),
            snap(D0, 10.0, volumeFallback(100_000)), cfg());
        assertEquals(1000, pm.positions().get(0).shares(), 1e-9);
        // 峰值 11，随后回撤到 9.8（-10.9%，命中 trailing 10%、未到 20% 清仓/止损）。
        pm.revalue(snap(D0, 11.0, volumeFallback(100_000)));
        var riskOrders = pm.generateRiskOrders(snap(D1, 9.8, volumeFallback(1000)), D1);
        var reduce = riskOrders.stream()
            .filter(o -> o instanceof Order.Adjust a && a.type() == AdjustType.REDUCE)
            .map(o -> (Order.Adjust) o).findFirst().orElse(null);
        assertNotNull(reduce, "风险单应包含回撤减半 REDUCE: " + riskOrders);
        assertTrue(reduce.reason().contains("回撤减半"));

        // 目标减 500，但 volume=1000 → 可成交 100 股 → 剩 900，reducedHalf 未标记。
        pm.beginDay();
        pm.apply(List.of(reduce), snap(D1, 9.8, volumeFallback(1000)), cfg());
        assertEquals(900, pm.positions().get(0).shares(), 1e-9);
        var fill = pm.fillsToday().get(0);
        assertEquals(Fill.FillType.REDUCE, fill.type());
        assertEquals(100, fill.shares(), 1e-9);
        assertEquals(980.0, fill.amount(), 1e-9);
        assertEquals(6.4798, fill.fee(), 1e-9);
        assertEquals(-20.0, pm.realizedPnlByCode().get(CODE), 1e-9);
        assertEquals(0, pm.totalExits());
        @SuppressWarnings("unchecked")
        var marked = (Set<String>) field(pm, "reducedHalf");
        assertFalse(marked.contains(CODE), "部分成交不得消费 reducedHalf 标记");

        // 下一日风险单仍应继续生成 REDUCE。
        var nextRisk = pm.generateRiskOrders(snap(D2, 9.8, volumeFallback(1000)), D2);
        assertTrue(nextRisk.stream().anyMatch(o -> o instanceof Order.Adjust a
                && a.type() == AdjustType.REDUCE && a.reason().contains("回撤减半")),
            "未完全成交后下一日风险单仍应 CONTINUE REDUCE: " + nextRisk);

        // 第二日给足量（volume=10000 cap=1000）：目标 450 → 整手 400 完全成交 → 标记 reducedHalf。
        pm.beginDay();
        pm.apply(nextRisk.stream().filter(o -> o instanceof Order.Adjust a
                && a.type() == AdjustType.REDUCE).toList(),
            snap(D2, 9.8, volumeFallback(10_000)), cfg());
        assertEquals(500, pm.positions().get(0).shares(), 1e-9);
        assertTrue(marked.contains(CODE), "目标减仓完全成交后应标记 reducedHalf");
        var afterMarked = pm.generateRiskOrders(snap(D2, 9.8, volumeFallback(10_000)), D2);
        assertTrue(afterMarked.stream().noneMatch(o -> o instanceof Order.Adjust a
                && a.type() == AdjustType.REDUCE),
            "标记后同日回撤不得重复 REDUCE: " + afterMarked);
    }

    @Test
    void reduceFullCloseCountsExitAndWinningByCyclePnl() {
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        // 第一轮：100 股 @10，REDUCE delta=1.0 @11 → 清仓，cyclePnl +100 → 胜。
        pm.apply(List.of(new Order.Enter(CODE, "甲", 0, 10.0, "买", 80, 1)),
            snapNoFallback(D0, 10.0), cfg());
        pm.beginDay();
        pm.apply(List.of(new Order.Adjust(CODE, AdjustType.REDUCE, 1.0, "清仓减仓")),
            snapNoFallback(D1, 11.0), cfg());
        assertTrue(pm.positions().isEmpty(), "REDUCE 全量应清仓");
        assertEquals(1, pm.totalExits());
        assertEquals(1, pm.winningTrades(), "cyclePnl=+100 应计 winningTrades");
        var fill = pm.fillsToday().get(0);
        assertEquals(Fill.FillType.REDUCE, fill.type());
        assertEquals(100, fill.shares(), 1e-9);
        assertEquals(1100.0, fill.amount(), 1e-9);

        // 第二轮：100 股 @10，REDUCE delta=1.0 @9 → 清仓，cyclePnl -100 → 不增加 winning。
        LocalDate d2 = D0.plusDays(2);
        pm.beginDay();
        pm.apply(List.of(new Order.Enter(CODE, "甲", 0, 10.0, "买", 80, 1)),
            snapNoFallback(d2, 10.0), cfg());
        pm.beginDay();
        pm.apply(List.of(new Order.Adjust(CODE, AdjustType.REDUCE, 1.0, "亏损减仓")),
            snapNoFallback(d2.plusDays(1), 9.0), cfg());
        assertTrue(pm.positions().isEmpty());
        assertEquals(2, pm.totalExits());
        assertEquals(1, pm.winningTrades(), "亏损 REDUCE 清仓不得增加 winningTrades");
        assertEquals(0.0, pm.realizedPnlByCode().get(CODE), 1e-9, "+100 与 -100 累计为 0");
    }

    @Test
    void reduceRejectedWhenNetProceedsNegativeAndCashUnchanged() {
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm.apply(List.of(new Order.Enter(CODE, "甲", 0, 0.02, "买", 80, 1)),
            snapNoFallback(D0, 0.02), cfg());
        assertEquals(100, pm.positions().get(0).shares(), 1e-9);
        double cashBefore = pm.availableCash();
        pm.beginDay();
        // 100 股 @0.01 仅得 1 元，最低佣金 5 元等费用 > 1 → 净额<0，拒绝且现金不变。
        pm.apply(List.of(new Order.Adjust(CODE, AdjustType.REDUCE, 1.0, "减仓")),
            snapNoFallback(D1, 0.01), cfg());
        assertEquals(100, pm.positions().get(0).shares(), 1e-9, "净额<0 必须保留原持仓");
        assertEquals(cashBefore, pm.availableCash(), 1e-9, "净额<0 拒绝时现金不得变化");
        assertTrue(pm.fillsToday().isEmpty(), "拒绝成交不得产生 Fill");
        assertEquals(0, pm.totalExits());
        assertTrue(pm.realizedPnlByCode().isEmpty());
    }

    // ── 5) ST 多板块涨跌停幅度 ────────────────────────────────

    private static MarketDataAccess stFallback(String name) {
        return new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate d, Market m) { return null; }
            @Override public OptionalDouble closingPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.of(10.0);
            }
            @Override public OptionalDouble openPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.of(10.0);
            }
            @Override public OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int l) {
                return OptionalDouble.of(10.0);
            }
            @Override public String stockName(String c, Market m, LocalDate d) { return name; }
            @Override public boolean isNewListing(String c, Market m, LocalDate d) { return false; }
        };
    }

    private static MarketSnapshot boardSnap(LocalDate d, String code, double price,
                                            MarketDataAccess fb) {
        return new MarketSnapshot(d, Market.CN, Map.of(code, price), Map.of(),
            Map.of(code, false), 0, 0, 50, 0, 1, fb, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
    }

    @Test
    void stLimitsVaryByBoardMain5GrowthStar20Bse30() {
        var broker = DefaultBroker.standard();
        LocalDate d = LocalDate.of(2025, 3, 10);
        var fb = stFallback("*ST甲");
        record Case(String code, double basePct) {}
        for (var c : List.of(
                new Case("600001", 0.10),
                new Case("300001", 0.20),
                new Case("688001", 0.20),
                new Case("920001", 0.30))) {
            double pct = c.basePct() == 0.10 ? 0.05 : c.basePct();
            double up = Math.round(10.0 * (1 + pct) * 100) / 100.0;
            double down = Math.round(10.0 * (1 - pct) * 100) / 100.0;
            var pos = new Position(c.code(), "*ST甲", "x", 100, 10.0,
                d.minusDays(2), d.minusDays(1), 10.0);
            assertFalse(broker.isBuyableAt(c.code(), up,
                    boardSnap(d, c.code(), up, fb)),
                c.code() + " ST 涨停 " + up + " 不可买");
            assertTrue(broker.isBuyableAt(c.code(), up - 0.02,
                    boardSnap(d, c.code(), up - 0.02, fb)),
                c.code() + " ST 涨停下方可买");
            assertFalse(broker.isSellableAt(pos, down,
                    boardSnap(d, c.code(), down, fb)),
                c.code() + " ST 跌停 " + down + " 不可卖");
            assertTrue(broker.isSellableAt(pos, down + 0.02,
                    boardSnap(d, c.code(), down + 0.02, fb)),
                c.code() + " ST 跌停上方可卖");
        }
    }
}
