package com.jujin.harness.backtest.portfolio;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Fill;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.*;

/** B6 剩余 P2 成交模型独立回归：参与率/部分成交、ST/新股涨跌停、历史印花税。 */
class B6P2TradeModelRegressionTest {

    private static final String CODE = "600001";
    private static final LocalDate D0 = LocalDate.of(2025, 3, 10);
    private static final LocalDate D1 = D0.plusDays(1);
    private static final LocalDate D2 = D0.plusDays(2);

    private static MarketDataAccess fallback(String name, boolean newListing, double volume,
                                             double prevClose) {
        return new MarketDataAccess() {
            @Override public MarketSnapshot snapshot(LocalDate d, Market m) { return null; }
            @Override public OptionalDouble closingPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.of(prevClose);
            }
            @Override public OptionalDouble openPrice(String c, Market m, LocalDate d) {
                return OptionalDouble.of(prevClose);
            }
            @Override public OptionalDouble lastAvailablePrice(String c, Market m, LocalDate d, int l) {
                return OptionalDouble.of(prevClose);
            }
            @Override public double volume(String c, Market m, LocalDate d) {
                return volume;
            }
            @Override public String stockName(String c, Market m, LocalDate d) {
                return name;
            }
            @Override public boolean isNewListing(String c, Market m, LocalDate d) {
                return newListing;
            }
        };
    }

    private static MarketSnapshot snap(LocalDate d, double price, MarketDataAccess fb) {
        return new MarketSnapshot(d, Market.CN, Map.of(CODE, price), Map.of(),
            Map.of(CODE, false), 0, 0, 50, 0, 1, fb, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
    }

    private static BacktestConfig cfg() {
        return new BacktestConfig(D0, D2, 100_000, "SH000905", 0);
    }

    @Test
    void participationCapsEnterAndAddAndPartialExitKeepsRemainingPosition() {
        // Enter 目标 500 股，但 volume=3000 → 参与率上限 floor(3000*10%/100)*100 = 300 股。
        var fbBuy = fallback("甲", false, 3000, 10.0);
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm.apply(List.of(new Order.Enter(CODE, "甲", 0, 10.0, "买", 80, 5)),
            snap(D0, 10.0, fbBuy), cfg());
        assertEquals(1, pm.positions().size());
        assertEquals(300, pm.positions().get(0).shares(), 1e-9,
            "买入应按 floor(volume*10%/100)*100 截断");
        assertEquals(10.0, pm.positions().get(0).avgCost(), 1e-9);
        var enterFill = pm.fillsToday().get(0);
        assertEquals(Fill.FillType.ENTER, enterFill.type());
        assertEquals(300, enterFill.shares(), 1e-9);
        assertEquals(3000.0, enterFill.amount(), 1e-9);
        assertEquals(8.03, enterFill.fee(), 1e-9, "3000买入费=佣金5+过户0.03+滑点3");
        assertEquals(100_000 - 3_008.03, pm.availableCash(), 1e-9);
        double cashAfterEnter = pm.availableCash();

        // 加仓：下一日 volume=1500 → cap=100；deltaRatio=1.0 理论可加 3 手，必须截为 1 手。
        pm.beginDay();
        var fbAdd = fallback("甲", false, 1500, 10.0);
        pm.apply(List.of(new Order.Adjust(CODE, AdjustType.ADD, 1.0, "加仓")),
            snap(D1, 10.0, fbAdd), cfg());
        assertEquals(400, pm.positions().get(0).shares(), 1e-9, "加仓应截断到参与率 100 股");
        assertEquals(10.0, pm.positions().get(0).avgCost(), 1e-9);
        var addFill = pm.fillsToday().get(0);
        assertEquals(Fill.FillType.ADD, addFill.type());
        assertEquals(100, addFill.shares(), 1e-9);
        assertEquals(1000.0, addFill.amount(), 1e-9);
        assertEquals(6.01, addFill.fee(), 1e-9, "1000买入费=佣金5+过户0.01+滑点1");
        assertEquals(cashAfterEnter - 1_006.01, pm.availableCash(), 1e-9);
        double cashAfterAdd = pm.availableCash();

        // 参与率不足 100 股：volume=500 → cap=0，加仓不成交。
        pm.beginDay();
        double sharesBeforeZeroCap = pm.positions().get(0).shares();
        pm.apply(List.of(new Order.Adjust(CODE, AdjustType.ADD, 0, "加仓", 2)),
            snap(D1, 10.0, fallback("甲", false, 500, 10.0)), cfg());
        assertEquals(sharesBeforeZeroCap, pm.positions().get(0).shares(), 1e-9);
        assertTrue(pm.fillsToday().isEmpty(), "可成交量不足一手不得成交");

        // 部分卖出：volume=1000 → cap=100；持仓 400，只卖 100，保留 300 与成本 10。
        pm.beginDay();
        pm.apply(List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "止盈")),
            snap(D2, 12.0, fallback("甲", false, 1000, 10.0)), cfg());
        assertEquals(1, pm.positions().size(), "部分成交应保留剩余持仓");
        var remain = pm.positions().get(0);
        assertEquals(300, remain.shares(), 1e-9);
        assertEquals(10.0, remain.avgCost(), 1e-9, "部分卖出不得改变剩余持仓成本");
        var partial = pm.fillsToday().get(0);
        assertEquals(Fill.FillType.EXIT, partial.type());
        assertEquals(100, partial.shares(), 1e-9);
        assertEquals(12.0, partial.price(), 1e-9);
        assertEquals(1200.0, partial.amount(), 1e-9);
        assertEquals(6.812, partial.fee(), 1e-9,
            "卖出费=印花税0.6+佣金5+过户0.012+滑点1.2");
        assertEquals(200.0, pm.realizedPnlByCode().get(CODE), 1e-9);
        assertEquals(0, pm.totalExits(), "部分成交不计 totalExits");
        assertEquals(0, pm.winningTrades(), "部分成交不计 winningTrades");
        double cashAfterPartial = cashAfterAdd + 1200.0 - 6.812;
        assertEquals(cashAfterPartial, pm.availableCash(), 1e-9);

        // 清仓：volume=5000 → cap=500 >= 剩余 300，全部卖出。
        pm.beginDay();
        pm.apply(List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "清仓")),
            snap(D2, 11.0, fallback("甲", false, 5000, 10.0)), cfg());
        assertTrue(pm.positions().isEmpty(), "清仓后无持仓");
        var full = pm.fillsToday().get(0);
        assertEquals(300, full.shares(), 1e-9);
        assertEquals(3300.0, full.amount(), 1e-9);
        assertEquals(9.983, full.fee(), 1e-9,
            "卖出费=印花税1.65+佣金5+过户0.033+滑点3.3");
        assertEquals(1, pm.totalExits(), "仅清仓计入 totalExits");
        assertEquals(1, pm.winningTrades(), "清仓盈利计入 winningTrades");
        assertEquals(500.0, pm.realizedPnlByCode().get(CODE), 1e-9);
        double expectedCash = 100_000 - 3_000 - 8.03 - 1_000 - 6.01
            + 1_200 - 6.812 + 3_300 - 9.983;
        assertEquals(expectedCash, pm.availableCash(), 1e-6, "现金守恒");
    }

    @Test
    void volumeInsufficientForOneLotBlocksEnterAndSell() {
        // 买入：volume=500 → cap=0（不足一手）不成交。
        var pm = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm.apply(List.of(new Order.Enter(CODE, "甲", 50_000, 10.0, "买", 80)),
            snap(D0, 10.0, fallback("甲", false, 500, 10.0)), cfg());
        assertTrue(pm.positions().isEmpty());
        assertTrue(pm.fillsToday().isEmpty());
        assertEquals(100_000, pm.availableCash(), 1e-9);

        // 卖出：正常买入 300 后，volume=500 → cap=0 < 100，跳过卖出保留持仓。
        var pm2 = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        pm2.apply(List.of(new Order.Enter(CODE, "甲", 0, 10.0, "买", 80, 3)),
            snap(D0, 10.0, fallback("甲", false, 3000, 10.0)), cfg());
        assertEquals(300, pm2.positions().get(0).shares(), 1e-9);
        pm2.beginDay();
        pm2.apply(List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "止盈")),
            snap(D1, 12.0, fallback("甲", false, 500, 10.0)), cfg());
        assertEquals(300, pm2.positions().get(0).shares(), 1e-9,
            "可卖量不足一手时不得部分成交");
        assertTrue(pm2.fillsToday().isEmpty());
    }

    @Test
    void noVolumeOrUnknownVolumeKeepsFullFillBehavior() {
        // fallback=null：不限制参与率。
        var noFb = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        var snapNull = new MarketSnapshot(D0, Market.CN, Map.of(CODE, 10.0), Map.of(),
            Map.of(CODE, false), 0, 0, 50, 0, 1, null, c -> List.of(),
            MarketSnapshot.PHASE_FULL);
        noFb.apply(List.of(new Order.Enter(CODE, "甲", 0, 10.0, "买", 80, 5)),
            snapNull, cfg());
        assertEquals(500, noFb.positions().get(0).shares(), 0.0,
            "fallback=null 无 volume 信息应全额成交");
        double cashAfterBuy = 100_000 - 5_000 - 10.05; // 5000买费=5+0.05+5
        assertEquals(cashAfterBuy, noFb.availableCash(), 1e-9);
        noFb.beginDay();
        noFb.apply(List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "止盈")),
            new MarketSnapshot(D1, Market.CN, Map.of(CODE, 10.0), Map.of(),
                Map.of(CODE, false), 0, 0, 50, 0, 1, null, c -> List.of(),
                MarketSnapshot.PHASE_FULL), cfg());
        assertTrue(noFb.positions().isEmpty(), "fallback=null 卖出应全额成交");
        assertEquals(500, noFb.fillsToday().get(0).shares(), 0.0);

        // volume=-1（未知）：同样全额。
        var unknownVol = new BacktestPortfolio(100_000, 1.0, 0.0, false, DefaultBroker.standard());
        var fbUnknown = fallback("甲", false, -1, 10.0);
        unknownVol.apply(List.of(new Order.Enter(CODE, "甲", 0, 10.0, "买", 80, 5)),
            snap(D0, 10.0, fbUnknown), cfg());
        assertEquals(500, unknownVol.positions().get(0).shares(), 0.0,
            "volume=-1 未知应保持全额");
        unknownVol.beginDay();
        unknownVol.apply(List.of(new Order.Exit(CODE, ExitReason.TAKE_PROFIT, "止盈")),
            snap(D1, 10.0, fbUnknown), cfg());
        assertTrue(unknownVol.positions().isEmpty());
        assertEquals(500, unknownVol.fillsToday().get(0).shares(), 0.0);
    }

    @Test
    void stFivePercentLimitsBlockBuyUpAndSellDown() {
        var broker = DefaultBroker.standard();
        LocalDate d = LocalDate.of(2025, 3, 10);
        var stFb = fallback("*ST甲", false, 1_000_000, 10.0);
        // ST 涨停 +5% = 10.50 → 不可买；10.49 可买。
        assertFalse(broker.isBuyableAt(CODE, 10.5, snap(d, 10.5, stFb)),
            "ST 涨停 +5% 不可买");
        assertTrue(broker.isBuyableAt(CODE, 10.49, snap(d, 10.49, stFb)),
            "ST +4.9% 应可买");
        var pos = new Position(CODE, "*ST甲", "x", 100, 10.0, d.minusDays(2), d.minusDays(1),
            10.0);
        // ST 跌停 -5% = 9.50 → 不可卖；9.51 可卖。
        assertFalse(broker.isSellableAt(pos, 9.5, snap(d, 9.5, stFb)),
            "ST 跌停 -5% 不可卖");
        assertTrue(broker.isSellableAt(pos, 9.51, snap(d, 9.51, stFb)),
            "ST -4.9% 应可卖");

        // 非 ST 主板 ±10%：+5% 与 -5% 均可交易。
        var normalFb = fallback("甲", false, 1_000_000, 10.0);
        assertTrue(broker.isBuyableAt(CODE, 10.5, snap(d, 10.5, normalFb)));
        assertTrue(broker.isSellableAt(pos, 9.5, snap(d, 9.5, normalFb)));
    }

    @Test
    void historicalStampTaxAndExplicitThreeArgFixedFees() {
        var standard = DefaultBroker.standard();
        // 卖出印花税：2023-08-28 前 0.1%，之后 0.05%。
        assertEquals(25.1, standard.sellFee(10_000, LocalDate.of(2022, 1, 4)), 1e-9,
            "2022-01-04 卖出印花税 0.1% → 10+5+0.1+10");
        assertEquals(25.1, standard.sellFee(10_000, LocalDate.of(2023, 8, 27)), 1e-9);
        assertEquals(20.1, standard.sellFee(10_000, LocalDate.of(2023, 8, 28)), 1e-9);
        assertEquals(20.1, standard.sellFee(10_000, LocalDate.of(2024, 1, 2)), 1e-9,
            "2024-01-02 卖出印花税 0.05% → 5+5+0.1+10");
        // 买入印花税：2008-09-19 前 0.1%，当天起 0。
        assertEquals(25.1, standard.buyFee(10_000, LocalDate.of(2008, 9, 18)), 1e-9,
            "2008-09-18 买入印花税 0.1%");
        assertEquals(15.1, standard.buyFee(10_000, LocalDate.of(2008, 9, 19)), 1e-9,
            "2008-09-19 起买入免征印花税");
        assertEquals(15.1, standard.buyFee(10_000, LocalDate.of(2024, 1, 2)), 1e-9);

        // 显式 3 参构造：固定费率、不随日期取历史印花税、无过户费/最低佣金/参与率限制。
        var fixed = new DefaultBroker(0.001, 0.00025, 0.0);
        assertEquals(1.0, fixed.maxParticipation(), 1e-9, "3 参构造默认不限制参与率");
        assertEquals(12.5, fixed.sellFee(10_000, LocalDate.of(2022, 1, 4)), 1e-9);
        assertEquals(12.5, fixed.sellFee(10_000, LocalDate.of(2024, 1, 2)), 1e-9,
            "显式构造固定 stamp=0.1% + 佣金 2.5");
        assertEquals(2.5, fixed.buyFee(10_000, LocalDate.of(2008, 9, 18)), 1e-9);
        assertEquals(2.5, fixed.buyFee(10_000, LocalDate.of(2024, 1, 2)), 1e-9,
            "显式构造买入不随日期加历史印花税");
    }
}
