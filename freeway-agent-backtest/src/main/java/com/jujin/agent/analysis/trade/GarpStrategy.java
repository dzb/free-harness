package com.jujin.agent.analysis.trade;

import com.jujin.agent.analysis.BatchScoreEngine.StockScore;
import com.jujin.agent.analysis.MarketSnapshot;
import com.jujin.agent.analysis.Position;
import com.jujin.agent.analysis.StrategyDef;

import java.time.LocalDate;
import java.util.*;

/**
 * GARP 型策略 — 月度审视，换股谨慎。
 *
 * <pre>
 * 持仓周期: 30-120 天
 * topN: 10
 * 入场: GARP 分 > 65
 * 出场: 止盈 +30% / 持仓 > 120 天 / 评分 < 40
 * 换股: 每 30 天检查一次，评分差 > 15 才换
 * </pre>
 */
public final class GarpStrategy implements TradingStrategy {

    private static final int TOP_N = 10;
    private static final int MIN_HOLDING = 30;
    private static final int MAX_HOLDING = 120;
    private static final double TAKE_PROFIT = 0.30;
    private static final double SCORE_FLOOR = 40;
    private static final int REVIEW_INTERVAL = 30;
    private static final double REPLACE_DELTA = 15;

    @Override
    public StrategyDef definition() { return StrategyDef.GARP; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);

        // 1. 出场
        for (Position pos : holdings) {
            int days = pos.holdingDays(date);

            if (pos.returnPct() >= TAKE_PROFIT) {
                orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                    "止盈 +30%"));
                continue;
            }
            if (days >= MAX_HOLDING) {
                orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                    "持仓到期 120天"));
                continue;
            }
            // 评分跌破底线
            var currentScore = findScore(pos.code(), todayRanked);
            if (currentScore.isPresent() && currentScore.get().garpScore() < SCORE_FLOOR) {
                orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                    "GARP评分跌破 " + SCORE_FLOOR));
                continue;
            }
            // 月度审视换股
            if (days >= MIN_HOLDING && days % REVIEW_INTERVAL == 0) {
                var better = findReplacement(pos, todayRanked, heldCodes);
                if (better.isPresent()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.RANK_DECLINE,
                        "月度检查: 升级换" + better.get().code()));
                    orders.add(new Order.Enter(better.get().code(), better.get().name(),
                        EntryMode.FULL, 0, snapshot.price(better.get().code()),
                        "GARP 升级: " + Math.round(better.get().garpScore())));
                    heldCodes.remove(pos.code());
                    heldCodes.add(better.get().code());
                }
            }
        }

        var exitedCodes = new HashSet<String>();
        orders.stream()
            .filter(o -> o instanceof Order.Exit)
            .forEach(o -> exitedCodes.add(((Order.Exit) o).code()));
        int slots = TOP_N - holdings.size() + exitedCodes.size();

        // 2. 入场
        for (StockScore s : todayRanked) {
            if (slots <= 0) break;
            if (heldCodes.contains(s.code()) || exitedCodes.contains(s.code())) continue;
            if (s.garpScore() >= 65) {
                orders.add(new Order.Enter(s.code(), s.name(), EntryMode.FULL,
                    0, snapshot.price(s.code()), "GARP高分入选: " + Math.round(s.garpScore())));
                heldCodes.add(s.code());
                slots--;
            }
        }

        return orders;
    }

    private Optional<StockScore> findReplacement(Position pos, List<StockScore> ranked,
                                                  Set<String> held) {
        var current = findScore(pos.code(), ranked);
        if (current.isEmpty()) return Optional.empty();
        double cur = current.get().garpScore();
        for (StockScore s : ranked) {
            if (held.contains(s.code())) continue;
            if (s.garpScore() - cur > REPLACE_DELTA) return Optional.of(s);
        }
        return Optional.empty();
    }

    private static Optional<StockScore> findScore(String code, List<StockScore> ranked) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst();
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }
}
