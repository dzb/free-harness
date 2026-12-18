package com.jujin.harness.backtest.portfolio;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 极小持仓卖出净额 < 最低佣金时拒绝成交，现金不得为负、持仓保留。 */
class TinyExitFeeRegressionTest {

    private static MarketSnapshot snap(LocalDate d, double price) {
        return new MarketSnapshot(d, Market.CN, Map.of("600001", price), Map.of(),
            Map.of("600001", false), 0, 0, 50, 0, 1, null, c -> List.of(), 2);
    }

    @Test
    void exitRejectedWhenProceedsCannotCoverMinCommission() {
        var d0 = LocalDate.of(2025, 3, 10);
        var d1 = d0.plusDays(1);
        var cfg = new BacktestConfig(d0, d1, 100_000, "SH000905", 0);
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm.apply(List.of(new Order.Enter("600001", "甲", 0, 100.0, "买", 80)),
            snap(d0, 100.0), cfg);
        assertEquals(100, pm.positions().get(0).shares(), 1e-9);
        double navBefore = pm.nav();
        pm.beginDay();
        // 100 股 @0.01 = 1 元所得，最低佣金 5 元 → 净额 < 0 必须拒绝
        pm.apply(List.of(new Order.Exit("600001", ExitReason.STOP_LOSS, "止损")),
            snap(d1, 0.01), cfg);
        assertFalse(pm.positions().isEmpty(), "净额为负的卖出必须拒绝并保留持仓");
        assertEquals(navBefore, pm.nav(), 1e-9, "现金/净值不得因被拒卖出变化");
        assertTrue(pm.fillsToday().isEmpty(), "不得产生成交");
    }
}
