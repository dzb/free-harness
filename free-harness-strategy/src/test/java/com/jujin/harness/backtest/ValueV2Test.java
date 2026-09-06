package com.jujin.harness.backtest;

import com.jujin.harness.backtest.trade.AdjustType;
import com.jujin.harness.backtest.trade.ExitReason;
import com.jujin.harness.backtest.trade.Order;
import com.jujin.harness.strategy.value.ValueStrategy;
import com.jujin.harness.data.Market;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.value.ValueParams;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/**
 * 逆向价值 V2 — 月K状态机 / 阶梯补仓 / aigu右侧确认 / 2周重评 的单元测试。
 * 全部基于内存快照 + 手工持仓，不依赖行情。
 */
class ValueV2Test {

    private static final LocalDate D0 = LocalDate.of(2025, 1, 6);

    private static MarketSnapshot snapshot(LocalDate date, int phase, Map<String, Double> prices) {
        var susp = new java.util.HashMap<String, Boolean>();
        prices.keySet().forEach(c -> susp.put(c, false));
        return new MarketSnapshot(date, Market.CN,
            prices, Map.of(), susp,
            0, 0, 60, 0, 2, null, c -> List.of(), phase);
    }

    private static Position held(String code, double cost, double price, LocalDate entry) {
        return new Position(code, "测试股", "value",
            1000, cost, entry, entry, price);
    }

    private static StockScore score(String code, double value, double fund,
                                    double val, double roadmap) {
        return new StockScore(code, "测试股", "测试",
            50, fund, 50, 50, value, 50, 50, val, roadmap, 50);
    }

    private static List<Order> ladderOrders(List<Order> orders) {
        return orders.stream().filter(o -> o instanceof Order.Adjust a
            && a.type() == AdjustType.ADD
            && a.reason().contains("阶梯补仓")).toList();
    }

    @Test
    void testLadderAddsAfterFifteenPercentDrop() {
        var vs = new ValueStrategy(ValueParams.defaults());

        // 观察 15 个交易日, 价格跌 16% → 触发第1档阶梯补仓
        var pos = held("000001", 10, 8.4, D0);
        var rank = List.of(score("000001", 70, 80, 60, 20));
        List<Order> last = List.of();
        for (int i = 0; i < 15; i++) {
            last = vs.evaluate(D0.plusDays(i), snapshot(D0.plusDays(i),
                MarketSnapshot.PHASE_FULL, Map.of("000001", 8.4)), List.of(pos), 800_000, rank);
        }
        var ladders = ladderOrders(last);
        assertEquals(1, ladders.size(), "跌16%且观察期结束应触发第1档阶梯补仓");
        assertTrue(((Order.Adjust) ladders.get(0)).reason().contains("1/2"), "应补第1档");
    }

    @Test
    void testLadderBlockedDuringObserveWindow() {
        var vs = new ValueStrategy(ValueParams.defaults());

        var pos = held("000001", 10, 8.0, D0);
        var rank = List.of(score("000001", 70, 80, 60, 20));
        // 只持有 5 个交易日, 观察期(10日)未满 → 即使跌20%也不补
        List<Order> last = List.of();
        for (int i = 0; i < 5; i++) {
            last = vs.evaluate(D0.plusDays(i), snapshot(D0.plusDays(i),
                MarketSnapshot.PHASE_FULL, Map.of("000001", 8.0)), List.of(pos), 800_000, rank);
        }
        assertTrue(ladderOrders(last).isEmpty(), "观察期内不应补仓");
    }

    @Test
    void testLadderBlockedWhenValueSlips() {
        var vs = new ValueStrategy(ValueParams.defaults());

        var pos = held("000001", 10, 8.8, D0);
        // 价值分 50 < 前提门 55 → 不补
        var rank = List.of(score("000001", 50, 80, 60, 20));
        List<Order> last = List.of();
        for (int i = 0; i < 15; i++) {
            last = vs.evaluate(D0.plusDays(i), snapshot(D0.plusDays(i),
                MarketSnapshot.PHASE_FULL, Map.of("000001", 8.8)), List.of(pos), 800_000, rank);
        }
        assertTrue(ladderOrders(last).isEmpty(), "价值分跌破55不应补仓");
    }

    @Test
    void testRightSideAddRequiresAiguStage() {
        var vs = new ValueStrategy(ValueParams.defaults());

        // 建仓后跌到 9 (低点), 再反弹 10% 到 9.9 — roadmap=60 洗盘确认才右侧加仓
        var pos = held("000001", 10, 9.9, D0);
        var rank = List.of(score("000001", 70, 80, 60, 60));
        // 第1天: 价格 9.0 记录持仓期最低价
        vs.evaluate(D0, snapshot(D0, MarketSnapshot.PHASE_FULL,
            Map.of("000001", 9.0)), List.of(pos), 800_000, rank);
        // 第2天: 反弹 10% 到 9.9
        var orders = vs.evaluate(D0.plusDays(1), snapshot(D0.plusDays(1),
            MarketSnapshot.PHASE_FULL, Map.of("000001", 9.9)), List.of(pos), 800_000, rank);
        boolean right = orders.stream().anyMatch(o -> o instanceof Order.Adjust a
            && a.type() == AdjustType.ADD && a.reason().contains("右侧aigu"));
        assertTrue(right, "反弹10%+路线图60应触发右侧aigu加仓");

        // roadmap=40 试盘(未确认) → 不加仓
        var vs2 = new ValueStrategy(ValueParams.defaults());

        var rank40 = List.of(score("000001", 70, 80, 60, 40));
        vs2.evaluate(D0, snapshot(D0, MarketSnapshot.PHASE_FULL,
            Map.of("000001", 9.0)), List.of(pos), 800_000, rank40);
        var orders40 = vs2.evaluate(D0.plusDays(1), snapshot(D0.plusDays(1),
            MarketSnapshot.PHASE_FULL, Map.of("000001", 9.9)), List.of(pos), 800_000, rank40);
        assertFalse(orders40.stream().anyMatch(o -> o instanceof Order.Adjust a
            && a.reason().contains("右侧aigu")), "路线图40未确认不加仓");
    }

    @Test
    void testBiweeklyReviewSellsDowngraded() {
        var vs = new ValueStrategy(ValueParams.defaults());

        var pos = held("000001", 10, 10, D0);
        // 价值分 50 < 50 不触发；这里使用排名滑落条件，需连续两次重评确认
        var rank = List.of(
            score("000002", 70, 80, 60, 20),
            score("000001", 49, 80, 60, 20));
        List<Order> last = List.of();
        for (int i = 0; i < 40; i++) {
            last = vs.evaluate(D0.plusDays(i), snapshot(D0.plusDays(i),
                MarketSnapshot.PHASE_FULL, Map.of("000001", 10.0)), List.of(pos), 800_000, rank);
        }
        boolean exited = last.stream().anyMatch(o -> o instanceof Order.Exit e
            && e.reason() == ExitReason.RANK_DECLINE && e.code().equals("000001"));
        assertTrue(exited, "连续两次重评确认后应卖出评分滑落的持仓");
    }

    @Test
    void testReviewMaxSellsCapped() {
        var vs = new ValueStrategy(ValueParams.defaults());

        // 3 只持仓全部滑落 → 单次重评最多卖 1 只
        var p1 = held("000001", 10, 10, D0);
        var p2 = held("000002", 10, 10, D0);
        var p3 = held("000003", 10, 10, D0);
        var rank = List.of(
            score("000004", 70, 80, 60, 20),
            score("000001", 49, 80, 60, 20),
            score("000002", 49, 80, 60, 20),
            score("000003", 49, 80, 60, 20));
        List<Order> last = List.of();
        for (int i = 0; i < 40; i++) {
            last = vs.evaluate(D0.plusDays(i), snapshot(D0.plusDays(i),
                MarketSnapshot.PHASE_FULL, Map.of("000001", 10.0, "000002", 10.0, "000003", 10.0)),
                List.of(p1, p2, p3), 800_000, rank);
        }
        long sells = last.stream().filter(o -> o instanceof Order.Exit e
            && e.reason() == ExitReason.RANK_DECLINE).count();
        assertEquals(1, sells, "单次重评最多卖出1只");
    }

    @Test
    void testWaitPhaseLimitsHoldings() {
        var vs = new ValueStrategy(ValueParams.defaults());

        // 空仓态(月K下行): maxHold=2, 首仓压缩为 16% 净值(20%×100%×0.8)
        var ranked = List.of(
            score("000001", 70, 80, 60, 20),
            score("000002", 70, 80, 60, 20),
            score("000003", 70, 80, 60, 20));
        var orders = vs.evaluate(D0, snapshot(D0, MarketSnapshot.PHASE_WAIT,
            Map.of("000001", 10.0, "000002", 10.0, "000003", 10.0)), List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertEquals(2, enters.size(), "空仓态最多新建2只");
        long lots = enters.stream().mapToLong(e -> (long) ((Order.Enter) e).targetLots()).sum();
        assertEquals(320, lots, "空仓态每只首仓=16%净值(160手@10), 两只共320手");
    }

    @Test
    void testProbePhaseLimitsHoldings() {
        var vs = new ValueStrategy(ValueParams.defaults());

        // 试探态(拐头): maxHold=3, 首仓 20% 净值(20%×100%×1.0)
        var ranked = List.of(
            score("000001", 70, 80, 60, 20),
            score("000002", 70, 80, 60, 20),
            score("000003", 70, 80, 60, 20));
        var orders = vs.evaluate(D0, snapshot(D0, MarketSnapshot.PHASE_PROBE,
            Map.of("000001", 10.0, "000002", 10.0, "000003", 10.0)), List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertEquals(3, enters.size(), "试探态最多新建3只");
        long lots = enters.stream().mapToLong(e -> (long) ((Order.Enter) e).targetLots()).sum();
        assertEquals(600, lots, "试探态每只首仓=20%净值(200手@10), 三只共600手");
    }

    @Test
    void testFullPhaseAllowsNormalSizing() {
        var vs = new ValueStrategy(ValueParams.defaults());

        var ranked = List.of(
            score("000001", 70, 80, 60, 20),
            score("000002", 70, 80, 60, 20),
            score("000003", 70, 80, 60, 20),
            score("000004", 70, 80, 60, 20));
        var orders = vs.evaluate(D0, snapshot(D0, MarketSnapshot.PHASE_FULL,
            Map.of("000001", 10.0, "000002", 10.0, "000003", 10.0, "000004", 10.0)),
            List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertEquals(4, enters.size(), "确认态最多新建4只(targetCount=常态4,holdCount=5)");
        var first = (Order.Enter) enters.get(0);
        assertEquals(200, first.targetLots(), "确认态首仓=20%净值(200手@10)");
    }
}
