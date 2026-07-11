package com.jujin.agent.analysis.trade;

import com.jujin.agent.analysis.BatchScoreEngine.StockScore;
import com.jujin.agent.analysis.MarketSnapshot;
import com.jujin.agent.analysis.Position;
import com.jujin.agent.analysis.StrategyDef;

import java.time.LocalDate;
import java.util.*;

/**
 * 价值型策略 — 择时控仓 + 越跌越买 + 止盈锁利。
 *
 * <pre>
 * 入场: 价值分 > 60 且基本面 > 55
 * 出场: 止盈 +50% / 基本面评分散落 < 40
 * 加仓: 浮亏 -10% 但价值评分仍 > 65 → 加仓 50%
 * 仓位: 择时分动态控制 (≥75→5, ≥60→3, ≥45→1, <45→0)
 * </pre>
 */
public final class ValueStrategy implements TradingStrategy {

    private static final int TOP_N = 5;
    private static final double TAKE_PROFIT = 0.50;
    private static final double SCORE_FLOOR = 40;
    private static final double ADD_DRAWDOWN = -0.10;
    private static final double ADD_SCORE_MIN = 65;
    private static final double ADD_RATIO = 0.5;

    @Override
    public StrategyDef definition() { return StrategyDef.VALUE; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);

        int targetCount = timingTargetCount(snapshot.timingScore());

        // ══ 择时空仓 → 全卖 ══
        if (targetCount == 0) {
            for (Position pos : holdings) {
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    String.format("择时空仓 评分%.0f", snapshot.timingScore())));
            }
        } else {
            // 1. 出场
            for (Position pos : holdings) {
                if (pos.returnPct() >= TAKE_PROFIT) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                        String.format("止盈 +%.0f%%", pos.returnPct() * 100)));
                    continue;
                }
                var score = findScore(pos.code(), todayRanked);
                if (score.isPresent() && score.get().fundamentalScore() < SCORE_FLOOR) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        "基本面恶化: " + Math.round(score.get().fundamentalScore())));
                }
            }

            var exited = exitedCodes(orders);

            // 2. 加仓: 浮亏但评分高 → 越跌越买
            for (Position pos : holdings) {
                if (exited.contains(pos.code())) continue;
                if (pos.returnPct() <= ADD_DRAWDOWN) {
                    var score = findScore(pos.code(), todayRanked);
                    if (score.isPresent() && score.get().valueScore() >= ADD_SCORE_MIN) {
                        orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, ADD_RATIO,
                            String.format("越跌越买 浮亏%.0f%% 评分%.0f",
                                pos.returnPct() * 100, score.get().valueScore())));
                    }
                }
            }

            // 3. 入场
            int slots = targetCount - holdings.size() + exited.size();
            for (StockScore s : todayRanked) {
                if (slots <= 0) break;
                if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
                if (s.valueScore() >= 55 && s.fundamentalScore() >= 40) {
                    double price = snapshot.price(s.code());
                    if (price <= 0) continue;
                    orders.add(new Order.Enter(s.code(), s.name(), EntryMode.SCALING, 0, price,
                        String.format("价值%.0f 择时%.0f", s.valueScore(), snapshot.timingScore())));
                    heldCodes.add(s.code());
                    slots--;
                }
            }
        }

        return orders;
    }

    private static int timingTargetCount(double timingScore) {
        if (timingScore >= 75) return 5;
        if (timingScore >= 60) return 3;
        if (timingScore >= 45) return 1;
        return 0;
    }

    private static Optional<StockScore> findScore(String code, List<StockScore> ranked) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst();
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }

    private static Set<String> exitedCodes(List<Order> orders) {
        var s = new HashSet<String>();
        for (Order o : orders) {
            if (o instanceof Order.Exit x) s.add(x.code());
        }
        return s;
    }
}
