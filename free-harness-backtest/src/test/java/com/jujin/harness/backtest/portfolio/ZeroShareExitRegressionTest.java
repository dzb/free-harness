package com.jujin.harness.backtest.portfolio;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.CorporateEventStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.*;

/** B6 P1-5 回归：送股产生零股后 Exit 应一次性卖出全部持仓（150 股而非 100 股）。 */
class ZeroShareExitRegressionTest {

    private static MarketSnapshot snap(LocalDate d, double price) {
        return new MarketSnapshot(d, Market.CN, Map.of("600001", price), Map.of(),
            Map.of("600001", false), 0, 0, 50, 0, 1, null, c -> List.of());
    }

    @Test
    void exitSellsAllSharesIncludingOddLotsAfterBonusIssue() {
        var t0 = LocalDate.of(2026, 1, 5);
        var t1 = t0.plusDays(1);
        var t2 = t0.plusDays(2);
        var cfg = new BacktestConfig(t0, t2, 10_000, "SH000905", 0);
        var pm = new BacktestPortfolio(10_000, 1.0, 0.0, false,
            new DefaultBroker(0, 0, 0));
        pm.apply(List.of(new Order.Enter("600001", "测试", 0, 10.0, "建仓", 80)),
            snap(t0, 10.0), cfg);
        assertEquals(100, pm.positions().get(0).shares(), 1e-9);

        // 1:0.5 送股 → 150 股
        var bonus = new CorporateEventStore.CorporateEvent(t1, BigDecimal.ZERO,
            new BigDecimal("0.5"), BigDecimal.ZERO, BigDecimal.ZERO, "test");
        pm.applyCorporateActions(t1, new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate d, Market m) { return null; }
            @Override public OptionalDouble closingPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.empty();
            }
            @Override public OptionalDouble openPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.empty();
            }
            @Override public OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d,
                                                               int ml) {
                return OptionalDouble.empty();
            }
            @Override public List<CorporateEventStore.CorporateEvent> corporateEvents(
                    String c, Market m, LocalDate d) {
                return t1.equals(d) ? List.of(bonus) : List.of();
            }
        }, Market.CN);
        double avg = pm.positions().get(0).avgCost();
        assertEquals(150, pm.positions().get(0).shares(), 1e-9);

        pm.beginDay();
        pm.apply(List.of(new Order.Exit("600001", ExitReason.TAKE_PROFIT, "止盈")),
            snap(t1, 12.0), cfg);
        assertTrue(pm.positions().isEmpty(), "Exit 后应清仓");
        var fills = pm.fillsToday();
        var exitFill = fills.get(fills.size() - 1);
        assertEquals(150.0, exitFill.shares(), 1e-9, "Exit 应卖出含零股的全部 150 股");
        assertEquals(1800.0, exitFill.amount(), 1e-9);
        assertEquals((12.0 - avg) * 150, pm.realizedPnlByCode().get("600001"), 1e-6);
        assertEquals(10_000 + (12.0 - avg) * 150, pm.nav(), 1e-6);
    }
}
