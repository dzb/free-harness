package com.jujin.harness.backtest.execution;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.*;

/** known-debt P2：历史印花税、ST ±5%、新股无涨跌幅、参与率截断/部分成交。 */
class B6DebtP2Test {

    private static MarketDataAccess fallback(String name, boolean newListing, double volume) {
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
            @Override public String stockName(String c, Market m, LocalDate d) { return name; }
            @Override public boolean isNewListing(String c, Market m, LocalDate d) {
                return newListing;
            }
        };
    }

    private static MarketSnapshot snap(LocalDate d, double price, MarketDataAccess fb) {
        return new MarketSnapshot(d, Market.CN, Map.of("600001", price), Map.of(),
            Map.of("600001", false), 0, 0, 50, 0, 1, fb, c -> List.of(), 2);
    }

    @Test
    void historicalStampTaxByDate() {
        var b = DefaultBroker.standard();
        // 2022: 卖出印花税 0.1% → 10 + 佣金5 + 过户0.1 + 滑点10 = 25.1
        assertEquals(25.1, b.sellFee(10_000, LocalDate.of(2022, 1, 5)), 1e-6);
        // 2024: 0.05% → 20.1
        assertEquals(20.1, b.sellFee(10_000, LocalDate.of(2024, 1, 5)), 1e-6);
        // 买入印花税：2008-09-19 前 0.1%，之后 0
        assertEquals(25.1, b.buyFee(10_000, LocalDate.of(2008, 9, 18)), 1e-6);
        assertEquals(15.1, b.buyFee(10_000, LocalDate.of(2008, 9, 22)), 1e-6);
        // 显式费率构造固定，不随日期变化
        var fixed = new DefaultBroker(0.0005, 0.00025, 0, 0.00001, 5.0);
        assertEquals(10.1, fixed.sellFee(10_000, LocalDate.of(2022, 1, 5)), 1e-6);
        assertEquals(5.1, fixed.buyFee(10_000, LocalDate.of(2008, 9, 18)), 1e-6);
    }

    @Test
    void stLimitFivePercentAndNewListingNoLimit() {
        LocalDate d = LocalDate.of(2025, 3, 10);
        var broker = DefaultBroker.standard();
        // ST 涨停 10.5 不可买；非 ST 10.5 可买
        assertFalse(broker.isBuyableAt("600001", 10.5, snap(d, 10.5, fallback("*ST甲", false, 1e9))));
        assertTrue(broker.isBuyableAt("600001", 10.5, snap(d, 10.5, fallback("甲", false, 1e9))));
        // 新股无涨跌幅：涨 20% 也可买
        assertTrue(broker.isBuyableAt("600001", 12.0, snap(d, 12.0, fallback("新股", true, 1e9))));
        assertFalse(broker.isBuyableAt("600001", 12.0, snap(d, 12.0, fallback("老股", false, 1e9))));
    }

    @Test
    void participationCapsEnterAndPartiallyFillsExit() {
        LocalDate d0 = LocalDate.of(2025, 3, 10);
        LocalDate d1 = d0.plusDays(1);
        var cfg = new BacktestConfig(d0, d1, 100_000, "SH000905", 0);
        // 成交量 1500，参与率 10% → 最多 100 股
        var fbBuy = fallback("甲", false, 1500);
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm.apply(List.of(new Order.Enter("600001", "甲", 50_000, 10.0, "买", 80)),
            snap(d0, 10.0, fbBuy), cfg);
        assertEquals(100, pm.positions().get(0).shares(), 1e-9, "参与率上限应截断买入");
        // 成交量 0 → maxShares 0，不足 100 股不成交
        var pmZero = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pmZero.apply(List.of(new Order.Enter("600001", "甲", 50_000, 10.0, "买", 80)),
            snap(d0, 10.0, fallback("甲", false, 0)), cfg);
        assertTrue(pmZero.positions().isEmpty(), "零可成交量不得买入");

        // 先买 300 股（volume 3000 → cap 300），次日 volume 1000 → cap 100，Exit 部分卖出 100 保留 200
        var pm2 = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm2.apply(List.of(new Order.Enter("600001", "甲", 50_000, 10.0, "买", 80)),
            snap(d0, 10.0, fallback("甲", false, 3000)), cfg);
        assertEquals(300, pm2.positions().get(0).shares(), 1e-9);
        double navBefore = pm2.nav();
        pm2.beginDay();
        pm2.apply(List.of(new Order.Exit("600001", ExitReason.TAKE_PROFIT, "止盈")),
            snap(d1, 10.0, fallback("甲", false, 1000)), cfg);
        assertEquals(1, pm2.positions().size(), "部分成交应保留剩余持仓");
        assertEquals(200, pm2.positions().get(0).shares(), 1e-9, "应只卖出参与率上限 100 股");
        assertEquals(100.0, pm2.fillsToday().get(0).shares(), 1e-9);
        assertTrue(pm2.nav() >= navBefore - 20, "现金守恒（仅扣少量费用）");
    }
}
