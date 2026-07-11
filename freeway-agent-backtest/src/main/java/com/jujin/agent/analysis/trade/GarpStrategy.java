package com.jujin.agent.analysis.trade;

import com.jujin.agent.analysis.BatchScoreEngine.StockScore;
import com.jujin.agent.analysis.MarketSnapshot;
import com.jujin.agent.analysis.Position;
import com.jujin.agent.analysis.StrategyDef;

import java.time.LocalDate;
import java.util.*;

/**
 * GARP 型策略 — 成长+估值+择时控仓。
 *
 * <pre>
 * 持仓: 择时分动态控制
 *   ≥75 → 5只(满仓) | ≥50 → 3只(正常) | ≥30→2只(谨慎) | <30→1只(底仓)
 * 周期: 30-120 天
 * 出场: 止盈 +30% / 持仓 > 120 天 / 评分 < 40
 * 换股: 每 30 天审视，评分差 > 15 才换
 * 因子: garpScore + PEG boost（来自 ScoringSignalProvider）
 * </pre>
 */
public final class GarpStrategy implements TradingStrategy {

    private static final int TOP_N = 5;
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

        // 择时仓位: GARP 永不空仓，最小 1 只
        int targetCount = timingTargetCount(snapshot.timingScore());

        // ══ 出场 ══
        if (targetCount == 1 && holdings.size() > 1) {
            // 择时降仓: 卖出超出目标的部分，保留 garpScore 最高的 1 只
            holdings.stream()
                .sorted(Comparator.comparingDouble(p -> {
                    var s = findScore(p.code(), todayRanked);
                    return s.map(stock -> -stock.garpScore()).orElse(0.0);
                }))
                .skip(1)
                .forEach(pos -> orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    String.format("择时降仓 评分%.0f", snapshot.timingScore()))));
        }

        for (Position pos : holdings) {
            if (orders.stream().anyMatch(o -> o instanceof Order.Exit e && e.code().equals(pos.code())))
                continue;
            int days = pos.holdingDays(date);

            if (pos.returnPct() >= TAKE_PROFIT) {
                orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                    String.format("止盈 +%.0f%%", pos.returnPct() * 100)));
                continue;
            }
            if (days >= MAX_HOLDING) {
                orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                    "持仓到期 " + days + "天"));
                continue;
            }
            var score = findScore(pos.code(), todayRanked);
            if (score.isPresent() && score.get().garpScore() < SCORE_FLOOR) {
                orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                    "GARP评分跌破 " + SCORE_FLOOR));
                continue;
            }
            // 月度审视换股
            if (days >= MIN_HOLDING && days % REVIEW_INTERVAL == 0) {
                var better = findReplacement(pos, todayRanked, heldCodes);
                if (better.isPresent()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.RANK_DECLINE,
                        "月度升级: " + better.get().code()));
                    orders.add(new Order.Enter(better.get().code(), better.get().name(),
                        EntryMode.FULL, 0, snapshot.price(better.get().code()),
                        "GARP升级 " + Math.round(better.get().garpScore())));
                    heldCodes.remove(pos.code());
                    heldCodes.add(better.get().code());
                }
            }
        }

        var exited = new HashSet<String>();
        orders.stream().filter(o -> o instanceof Order.Exit)
            .forEach(o -> exited.add(((Order.Exit) o).code()));

        // ══ 入场 ══
        int slots = targetCount - (holdings.size() - exited.size());
        for (StockScore s : todayRanked) {
            if (slots <= 0) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (s.garpScore() < 45) break;
            double price = snapshot.price(s.code());
            if (price <= 0) continue;
            orders.add(new Order.Enter(s.code(), s.name(), EntryMode.FULL, 0, price,
                String.format("GARP%.0f 择时%.0f", s.garpScore(), snapshot.timingScore())));
            slots--;
        }

        return orders;
    }

    /** 择时: 永不空仓，底仓 1 只。 */
    private static int timingTargetCount(double timingScore) {
        if (timingScore >= 75) return 5;
        if (timingScore >= 50) return 3;
        if (timingScore >= 30) return 2;
        return 1;  // 极端熊市保留 1 只底仓
    }

    private Optional<StockScore> findReplacement(Position pos, List<StockScore> ranked,
                                                  Set<String> held) {
        var cur = findScore(pos.code(), ranked);
        if (cur.isEmpty()) return Optional.empty();
        double curScore = cur.get().garpScore();
        for (StockScore s : ranked) {
            if (held.contains(s.code())) continue;
            if (s.garpScore() - curScore > REPLACE_DELTA) return Optional.of(s);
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
