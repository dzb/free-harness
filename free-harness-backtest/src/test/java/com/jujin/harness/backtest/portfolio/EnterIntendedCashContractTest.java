package com.jujin.harness.backtest.portfolio;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.Fill;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** C2 Enter.intendedCash 成交模型独立回归。 */
class EnterIntendedCashContractTest {

    private static final LocalDate D = LocalDate.of(2025, 3, 10);
    private static final String CODE = "000001";

    private static MarketSnapshot snapshot(double price) {
        return new MarketSnapshot(D, Market.CN, Map.of(CODE, price), Map.of(),
            Map.of(CODE, false), 0, 0, 50, 0, 1, null, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
    }

    private static BacktestConfig config() {
        return BacktestConfig.standard(D, D);
    }

    @Test
    void intendedCashBuysWholeLotsWithinBudgetAndFeeMargin() {
        // 预算 1006.00 @10：1 手需 1000 + 6.01 费用 = 1006.01 > 预算 → 不成交。
        var noFill = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        noFill.apply(List.of(new Order.Enter(CODE, "甲", 1006.00, 10.0, "买", 80)),
            snapshot(10.0), config());
        assertTrue(noFill.positions().isEmpty(), "预算不足以覆盖一手+费用时不得成交");
        assertTrue(noFill.fillsToday().isEmpty());
        assertEquals(100_000, noFill.availableCash(), 1e-9, "不成交时现金不变");

        // 预算 1006.02 @10：刚好覆盖 1 手+费用 → 100 股。
        var oneLot = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        oneLot.apply(List.of(new Order.Enter(CODE, "甲", 1006.02, 10.0, "买", 80)),
            snapshot(10.0), config());
        assertEquals(1, oneLot.positions().size());
        assertEquals(100, oneLot.positions().get(0).shares(), 0.0);
        var f1 = oneLot.fillsToday().get(0);
        assertEquals(Fill.FillType.ENTER, f1.type());
        assertEquals(100, f1.shares(), 0.0);
        assertEquals(1_000.0, f1.amount(), 1e-9);
        assertEquals(6.01, f1.fee(), 1e-9, "买入费用=最低佣金5+过户0.01+滑点1");
        assertEquals(100_000 - 1_006.01, oneLot.availableCash(), 1e-9);
        assertEquals(6.01, oneLot.todayFees(), 1e-9);

        // 预算 10015.20 覆盖 1000 股+15.10 费用。
        var tenLots = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        tenLots.apply(List.of(new Order.Enter(CODE, "甲", 10_015.20, 10.0, "买", 80)),
            snapshot(10.0), config());
        assertEquals(1_000, tenLots.positions().get(0).shares(), 0.0);
        assertEquals(15.10, tenLots.fillsToday().get(0).fee(), 1e-9);
        assertEquals(100_000 - 10_015.10, tenLots.availableCash(), 1e-9);

        // 预算 10015.00 差 0.10 覆盖 1000 股费用 → 自动降为 900 股（9 手）。
        var nineLots = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        nineLots.apply(List.of(new Order.Enter(CODE, "甲", 10_015.00, 10.0, "买", 80)),
            snapshot(10.0), config());
        assertEquals(900, nineLots.positions().get(0).shares(), 0.0,
            "费用余量不足时降手而不是超预算");
        var f9 = nineLots.fillsToday().get(0);
        assertEquals(9_000.0, f9.amount(), 1e-9);
        assertEquals(14.09, f9.fee(), 1e-9, "900股费用=佣金5+过户0.09+滑点9");
        assertEquals(100_000 - 9_014.09, nineLots.availableCash(), 1e-9);

        // 零费用 broker：10000 预算正好 1000 股。
        var zeroFee = new BacktestPortfolio(100_000, 1.0, 0.0, false, new DefaultBroker(0, 0, 0));
        zeroFee.apply(List.of(new Order.Enter(CODE, "甲", 10_000, 10.0, "买", 80)),
            snapshot(10.0), config());
        assertEquals(1_000, zeroFee.positions().get(0).shares(), 0.0);
        assertEquals(0.0, zeroFee.fillsToday().get(0).fee(), 1e-9);
    }

    @Test
    void intendedCashRespectsSingleMaxPctWithFeeMargin() {
        // 单票上限 20%×100000=20000：90000 预算被截到 20000；20 手需 20000+25.20 费用，
        // 超出上限预算 → 降为 19 手（19000+24.19）。
        var capped = new BacktestPortfolio(100_000, 0.20, 0.0, false, DefaultBroker.standard());
        capped.apply(List.of(new Order.Enter(CODE, "甲", 90_000, 10.0, "买", 80)),
            snapshot(10.0), config());
        assertEquals(1_900, capped.positions().get(0).shares(), 0.0,
            "intendedCash 受 singleMaxPct 上限且含费用余量");
        var fill = capped.fillsToday().get(0);
        assertEquals(19_000.0, fill.amount(), 1e-9);
        assertEquals(24.19, fill.fee(), 1e-9);
        assertTrue(capped.positions().get(0).marketValue() <= 0.20 * capped.nav() + 1e-6,
            "成交后单票市值不得超过 singleMaxPct×净值");
        assertEquals(100_000 - 19_024.19, capped.availableCash(), 1e-9);

        // 零费用对照：上限 20000 → 正好 2000 股。
        var zero = new BacktestPortfolio(100_000, 0.20, 0.0, false, new DefaultBroker(0, 0, 0));
        zero.apply(List.of(new Order.Enter(CODE, "甲", 90_000, 10.0, "买", 80)),
            snapshot(10.0), config());
        assertEquals(2_000, zero.positions().get(0).shares(), 0.0);
    }

    @Test
    void targetLotsTakesPriorityOverIntendedCash() {
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        // targetLots=2 优先于 intendedCash=50000（否则会买 5000 股）。
        pm.apply(List.of(new Order.Enter(CODE, "甲", 50_000, 10.0, "买", 80, 2)),
            snapshot(10.0), config());
        assertEquals(200, pm.positions().get(0).shares(), 0.0,
            "targetLots 优先于 intendedCash");
        var fill = pm.fillsToday().get(0);
        assertEquals(2_000.0, fill.amount(), 1e-9);
        assertEquals(7.02, fill.fee(), 1e-9, "2000股费用=佣金5+过户0.02+滑点2");
        assertEquals(100_000 - 2_007.02, pm.availableCash(), 1e-9);
    }

    @Test
    void nonPositiveIntendedCashFallsBackToPyramidBaseLots() {
        var pyramid = new BacktestPortfolio.PyramidParams(
            3, 0.05, 1, 4, 0.001, 0.20, 0.20, 0.20, 0.10);
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false,
            DefaultBroker.standard(), pyramid);
        pm.apply(List.of(new Order.Enter(CODE, "甲", 0.0, 10.0, "买", 80)),
            snapshot(10.0), config());
        assertEquals(300, pm.positions().get(0).shares(), 0.0,
            "intendedCash=0 应回退 pyramid.baseLots=3 手");
        var fill = pm.fillsToday().get(0);
        assertEquals(3_000.0, fill.amount(), 1e-9);
        assertEquals(8.03, fill.fee(), 1e-9, "3000股费用=佣金5+过户0.03+滑点3");
        assertEquals(100_000 - 3_008.03, pm.availableCash(), 1e-9);

        // negative intendedCash 同样回退 baseLots。
        var pmNeg = new BacktestPortfolio(100_000, 1.0, 0.0, false,
            DefaultBroker.standard(), pyramid);
        pmNeg.apply(List.of(new Order.Enter(CODE, "甲", -500.0, 10.0, "买", 80)),
            snapshot(10.0), config());
        assertEquals(300, pmNeg.positions().get(0).shares(), 0.0);
    }
}
