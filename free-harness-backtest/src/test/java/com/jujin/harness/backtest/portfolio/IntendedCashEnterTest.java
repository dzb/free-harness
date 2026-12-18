package com.jujin.harness.backtest.portfolio;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Enter.intendedCash 语义：按预算买整手（含费用余量），不回退 pyramid.baseLots。 */
class IntendedCashEnterTest {

    private static MarketSnapshot snap(LocalDate d, double price) {
        return new MarketSnapshot(d, Market.CN, Map.of("000001", price), Map.of(),
            Map.of("000001", false), 0, 0, 50, 0, 1, null, c -> List.of(), 2);
    }

    @Test
    void intendedCashBuysWholeLotsWithinBudgetWithFeeMargin() {
        LocalDate d = LocalDate.of(2025, 3, 10);
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false, new DefaultBroker(0, 0, 0));
        var cfg = BacktestConfig.standard(d, d);
        // 预算 10000 @10 → 1000 股（10 手），不应回退 baseLots
        pm.apply(List.of(new Order.Enter("000001", "甲", 10_000, 10.0, "买", 80)),
            snap(d, 10.0), cfg);
        assertEquals(1000, pm.positions().get(0).shares(), 0.001);

        // 含最低佣金 5：预算 10050 @10，1000 股需 10000+5 = 10005 <= 10050，可买 1000 股
        var pm2 = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm2.apply(List.of(new Order.Enter("000001", "甲", 10_050, 10.0, "买", 80)),
            snap(d, 10.0), cfg);
        assertEquals(1000, pm2.positions().get(0).shares(), 0.001);

        // 预算不足以覆盖 1000 股费用（10002 < 10005）：降为 900 股
        var pm3 = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm3.apply(List.of(new Order.Enter("000001", "甲", 10_002, 10.0, "买", 80)),
            snap(d, 10.0), cfg);
        assertEquals(900, pm3.positions().get(0).shares(), 0.001);

        // targetLots 优先于 intendedCash
        var pm4 = new BacktestPortfolio(100_000, 1.0, 0.0, false, new DefaultBroker(0, 0, 0));
        pm4.apply(List.of(new Order.Enter("000001", "甲", 50_000, 10.0, "买", 80, 2)),
            snap(d, 10.0), cfg);
        assertEquals(200, pm4.positions().get(0).shares(), 0.001);
    }

    @Test
    void intendedCashRespectsSingleMaxPct() {
        LocalDate d = LocalDate.of(2025, 3, 10);
        // 单票上限 20% of 100000 = 20000 → 预算 90000 只买 2000 股
        var pm = new BacktestPortfolio(100_000, 0.20, 0.0, false, new DefaultBroker(0, 0, 0));
        pm.apply(List.of(new Order.Enter("000001", "甲", 90_000, 10.0, "买", 80)),
            snap(d, 10.0), BacktestConfig.standard(d, d));
        assertEquals(2000, pm.positions().get(0).shares(), 0.001);
    }
}
