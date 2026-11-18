package com.jujin.harness.backtest;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;

import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.strategy.value.ValueStrategy;
import com.jujin.harness.market.Market;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.value.ValueParams;
import java.time.LocalDate;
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

    private static List<Order> brickOrders(List<Order> orders) {
        return orders.stream().filter(o -> o instanceof Order.Adjust a
            && a.type() == AdjustType.ADD
            && a.reason().contains("垒砖")).toList();
    }

    private static List<Order> ladderOrders(List<Order> orders) {
        return orders.stream().filter(o -> o instanceof Order.Adjust a
            && a.type() == AdjustType.ADD
            && a.reason().contains("阶梯补仓")).toList();
    }

    @Test
    void testDropBrickAfterFurtherSixPercentDrop() {
        var vs = new ValueStrategy(ValueParams.defaults());

        // 垒砖模型（默认）: 老仓位从 1 砖起算，砖间隔 2 个交易日后，
        // 价格较上一砖再跌 ≥6% → 补一砖（净值 3%）
        var pos = held("000001", 10, 8.4, D0);
        var rank = List.of(score("000001", 70, 80, 60, 20));
        List<Order> last = List.of();
        // 前 3 天价格持平：建立上砖价 8.4、砖间隔到期
        for (int i = 0; i < 3; i++) {
            last = vs.evaluate(D0.plusDays(i), snapshot(D0.plusDays(i),
                MarketSnapshot.PHASE_WAIT, Map.of("000001", 8.4)), List.of(pos), 800_000, rank);
        }
        assertTrue(brickOrders(last).isEmpty(), "价格未再跌不补砖");
        // 第 4 天跌到 7.8（≤ 8.4×0.94）→ 补第 2 砖
        // lots = floor(nav×3% / price / 100) = floor(807800×0.03 / 7.8 / 100) = 31
        last = vs.evaluate(D0.plusDays(3), snapshot(D0.plusDays(3),
            MarketSnapshot.PHASE_WAIT, Map.of("000001", 7.8)), List.of(pos), 800_000, rank);
        var bricks = brickOrders(last);
        assertEquals(1, bricks.size(), "较上砖再跌6%应补一砖");
        var b = (Order.Adjust) bricks.get(0);
        assertTrue(b.reason().contains("2/8"), "应补第2/8砖: " + b.reason());
        assertEquals(31, b.lots(), "单砖 = 净值3%: " + b.reason());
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
    void testRightSideAddSupersededByBrickModel() {
        // 垒砖模型（默认）下旧的"右侧aigu加仓"不再触发 —
        // 逆击加速改由砖模型的 counterStrike 路径承担（R2 有效逆击/R4 双底突破时该砖×2）。
        // 钉住行为切换：旧模型的触发条件（反弹≥10% + roadmap≥60 + 价值≥65）在
        // 价格未再跌 6% 时不应产生任何加仓。
        var vs = new ValueStrategy(ValueParams.defaults());

        var pos = held("000001", 10, 9.9, D0);
        var rank = List.of(score("000001", 70, 80, 60, 60));
        // 第1天: 价格 9.0 记录低点 + 上砖价
        vs.evaluate(D0, snapshot(D0, MarketSnapshot.PHASE_WAIT,
            Map.of("000001", 9.0)), List.of(pos), 800_000, rank);
        // 第2天: 反弹 10% 到 9.9 — 旧模型会在此右侧加仓，砖模型不加（未再跌）
        var orders = vs.evaluate(D0.plusDays(1), snapshot(D0.plusDays(1),
            MarketSnapshot.PHASE_WAIT, Map.of("000001", 9.9)), List.of(pos), 800_000, rank);
        assertFalse(orders.stream().anyMatch(o -> o instanceof Order.Adjust a
                && a.type() == AdjustType.ADD),
            "砖模型下反弹不加仓（逆击走砖路径）");

        // roadmap=40 试盘(未确认)同样不加 — 双保险
        var vs2 = new ValueStrategy(ValueParams.defaults());
        var rank40 = List.of(score("000001", 70, 80, 60, 40));
        vs2.evaluate(D0, snapshot(D0, MarketSnapshot.PHASE_WAIT,
            Map.of("000001", 9.0)), List.of(pos), 800_000, rank40);
        var orders40 = vs2.evaluate(D0.plusDays(1), snapshot(D0.plusDays(1),
            MarketSnapshot.PHASE_WAIT, Map.of("000001", 9.9)), List.of(pos), 800_000, rank40);
        assertFalse(orders40.stream().anyMatch(o -> o instanceof Order.Adjust a
                && a.type() == AdjustType.ADD), "路线图40未确认不加仓");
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
    void testWaitPhaseBrickEntrySizing() {
        // 垒砖模型（默认）: WAIT 不再限 2 只/折价 0.8 — 与 PROBE 同为 3% 一砖建仓
        var vs = new ValueStrategy(ValueParams.defaults());

        var ranked = List.of(
            score("000001", 70, 80, 60, 20),
            score("000002", 70, 80, 60, 20),
            score("000003", 70, 80, 60, 20));
        var orders = vs.evaluate(D0, snapshot(D0, MarketSnapshot.PHASE_WAIT,
            Map.of("000001", 10.0, "000002", 10.0, "000003", 10.0)), List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertEquals(3, enters.size(), "垒砖模型空仓态不压 2 只上限");
        for (var e : enters)
            assertEquals(30, ((Order.Enter) e).targetLots(), "首仓=3%净值一砖(30手@10)");
    }

    @Test
    void testProbePhaseBrickEntrySizing() {
        // 垒砖模型（默认）: WAIT/PROBE 不再压仓/折价 — 单票靠"砖"逐步建到上限，
        // 首仓 = 净值 3% 一砖（30手@10，百万净值），状态机只决定总仓上限（8 只）
        var vs = new ValueStrategy(ValueParams.defaults());

        var ranked = List.of(
            score("000001", 70, 80, 60, 20),
            score("000002", 70, 80, 60, 20),
            score("000003", 70, 80, 60, 20));
        var orders = vs.evaluate(D0, snapshot(D0, MarketSnapshot.PHASE_PROBE,
            Map.of("000001", 10.0, "000002", 10.0, "000003", 10.0)), List.of(), 1_000_000, ranked);
        var enters = orders.stream().filter(o -> o instanceof Order.Enter).toList();
        assertEquals(3, enters.size(), "垒砖模型试探态不压 3 只上限");
        for (var e : enters)
            assertEquals(30, ((Order.Enter) e).targetLots(), "首仓=3%净值一砖(30手@10)");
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
