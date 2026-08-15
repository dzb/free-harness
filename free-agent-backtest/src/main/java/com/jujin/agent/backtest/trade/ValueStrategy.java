package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.backtest.Position;
import com.jujin.agent.backtest.StrategyParams.TimingPolicy;
import com.jujin.agent.backtest.StrategyParams.TradeParams;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.data.service.SectorRSService;
import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.StrategyDef;
import java.time.LocalDate;
import java.util.*;


/**
 * 价值型策略 — 等价值回归，越跌越买。
 *
 * <p>出场通过 {@link ExitRule} 列表组合（信号破位/估值过高/基本面恶化/50%止盈）。
 * 加仓为策略特有逻辑：<b>越跌越买</b>（浮亏达到 addDrawdown 时按 addRatio 补仓），
 * 与因子层的逆向/估值权重一致；入场为最小手数底仓，不追涨。
 */
public final class ValueStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;
    private final SectorRSService sectorRSService;
    private final boolean monitoringEnabled;
    private final List<ExitRule> exitRules;
    private static final double OVERVALUATION_EXIT = 25;

    public ValueStrategy(TradeParams tradeParams, TimingPolicy timingPolicy,
                         SectorRSService sectorRSService) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
        this.sectorRSService = sectorRSService;
        this.monitoringEnabled = sectorRSService != null;
        var rules = new ArrayList<ExitRule>();
        rules.add(new ExitRule.SignalReversal(tp.scoreFloor(), StockScore::valueScore));
        if (tp.takeProfit() > 0) {
            rules.add(new ExitRule.TakeProfit(tp.takeProfit())); // 估值回归完成落袋
        }
        this.exitRules = List.copyOf(rules);
    }

    public ValueStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this(tradeParams, timingPolicy, null);
    }

    public ValueStrategy() {
        this(StrategyParams.value().trade(), StrategyParams.value().timing(), null);
    }

    @Override public StrategyDef definition() { return StrategyDef.VALUE; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);
        int targetCount = timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d());

        if (targetCount == 0) {
            for (Position pos : holdings)
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    String.format("择时空仓 评分%.0f", snapshot.timingScore())));
        } else {
            // 出场：ExitRule 列表 + 价值特有逻辑
            for (Position pos : holdings) {
                var score = findScore(pos.code(), todayRanked);

                // 通用出场规则
                boolean ruleExited = false;
                for (var rule : exitRules) {
                    var exit = rule.check(pos, score, snapshot, date);
                    if (exit.isPresent()) { orders.add(exit.get()); ruleExited = true; break; }
                }
                if (ruleExited) continue;
                if (score.isEmpty()) continue;

                // 估值过高
                if (score.get().valuationScore() < OVERVALUATION_EXIT) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        "估值过高: " + Math.round(score.get().valuationScore())));
                    continue;
                }

                // 基本面恶化 / 崩溃
                double fs = score.get().fundamentalScore();
                if (fs < tp.scoreFloor()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("基本面恶化 %.0f<%.0f", fs, tp.scoreFloor())));
                } else if (fs < 25) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("基本面崩溃 %.0f", fs)));
                } else if (pos.returnPct() < -0.20 && pos.holdingDays(date) > 90) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("价值陷阱 亏损%.0f%% %d天", pos.returnPct()*100, pos.holdingDays(date))));
                }
            }

            var exited = exitedCodes(orders);

            // 越跌越买: 持仓浮亏 ≥ addDrawdown(10%) 时按 addRatio 补仓 —
            // 与因子层逆向/估值权重一致, 替代 PortfolioManager 的浮盈加仓(已对 VALUE 关闭)
            if (tp.addDrawdown() < 0) {
                double nav = nav(holdings, availableCash);
                for (Position pos : holdings) {
                    if (exited.contains(pos.code())) continue;
                    double dd = pos.returnPct();
                    if (dd > tp.addDrawdown() || dd <= tp.addDrawdown() - 0.10) continue; // 仅当前档
                    var score = findScore(pos.code(), todayRanked);
                    if (score.isEmpty() || score.get().valueScore() < tp.addScoreMin()) continue; // 评分门控
                    double price = snapshot.price(pos.code());
                    if (price <= 0) continue;
                    // 补仓量 = 单票目标上限 × addRatio (默认 20%×50%=10%净值/档)
                    int lots = (int) Math.max(1,
                        Math.floor(nav * (tp.singleMaxPct() / 100.0) * tp.addRatio() / price / 100));
                    orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, 0,
                        String.format("越跌越买 回撤%.0f%% 档%d",
                            dd * 100, pos.addCount() + 1), lots));
                }
            }

            // 入场
            int maxHold = Math.min(tp.holdCount(), targetCount);
            int slots = maxHold - (int) holdings.stream().filter(p -> !exited.contains(p.code())).count();
            for (StockScore s : todayRanked) {
                if (slots <= 0) break;
                if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
                if (s.valueScore() >= tp.entryValueMin() && s.fundamentalScore() >= tp.entryFundMin()
                        && s.valuationScore() >= OVERVALUATION_EXIT + 30) {
                    double price = snapshot.price(s.code());
                    if (price <= 0) continue;
                    String reason = monitoringEnabled
                        ? String.format("价值%.0f RS加速%.0f", s.valueScore(),
                            sectorRSService.getStockRSAccel(s.code(), date))
                        : String.format("价值%.0f 择时%.0f", s.valueScore(), snapshot.timingScore());
                    // 价值策略按目标仓位建仓: 首仓 = 单票上限 × 首仓比例 (默认 20%×50%=10%净值),
                    // 之后由本策略"越跌越买"补仓 (PortfolioManager 浮盈加仓已对 VALUE 关闭)
                    double nav = nav(holdings, availableCash);
                    double targetValue = nav * (tp.singleMaxPct() / 100.0) * tp.firstEntryRatio();
                    int targetLots = (int) Math.max(1, Math.floor(targetValue / price / 100));
                    double intendedCash = targetLots * price * 100;
                    orders.add(new Order.Enter(s.code(), s.name(), intendedCash, price, reason,
                        (int)s.valueScore(), targetLots));
                    heldCodes.add(s.code());
                    slots--;
                }
            }
        }
        return orders;
    }

    private static double nav(List<Position> holdings, double cash) {
        return cash + holdings.stream().mapToDouble(Position::marketValue).sum();
    }

    private static Optional<StockScore> findScore(String code, List<StockScore> ranked) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst();
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>(); holdings.forEach(p -> s.add(p.code())); return s;
    }

    private static Set<String> exitedCodes(List<Order> orders) {
        var s = new HashSet<String>();
        for (Order o : orders) if (o instanceof Order.Exit x) s.add(x.code());
        return s;
    }
}
