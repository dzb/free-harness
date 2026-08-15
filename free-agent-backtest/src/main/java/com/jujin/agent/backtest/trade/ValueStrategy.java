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
 * 价值型策略 — 逆向 + 价值：等价值回归，先上一成仓，一直持有。
 *
 * <p><b>逆向</b>：不入场即不追高，入场估值门槛 55 分（便宜才买），
 * 首仓 = 单票上限 × 首仓比例（默认 20%×50% = 一成净值）。
 *
 * <p><b>加仓两触发放置</b>（越跌越买 + 翻转确认），前提是<b>公司无恶化</b>
 * （fundamentalScore ≥ scoreFloor，与退出语义对称）：
 * <ol>
 *   <li><b>左侧</b>：从建仓位置下跌 ≥ {@code addDrawdown}（默认 20%）—
 *       经营无碍只因情绪错杀，越跌越买</li>
 *   <li><b>右侧</b>：从持仓期最低价反弹 ≥ {@value #REVERSAL_BOUNCE}（10%）—
 *       趋势翻转确认后加仓</li>
 * </ol>
 * 两档各自最多加一次，且需 valueScore ≥ {@code addScoreMin}(65) 确认价值仍在。
 *
 * <p>出场与仓位管理：
 * <ul>
 *   <li>个股整体收益(相对成本) ≥ {@code takeProfit}(50%) → <b>减半落袋</b>（锁定利润一次，剩余持有吃后续涨幅）</li>
 *   <li>从峰值回撤 ≥20% → 清仓（组合级，{@code PortfolioManager.PyramidParams}）</li>
 *   <li>信号破位 / 估值过高 / 基本面恶化 / 价值陷阱 → 退出</li>
 * </ul>
 */
public final class ValueStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;
    private final SectorRSService sectorRSService;
    private final boolean monitoringEnabled;
    private final List<ExitRule> exitRules;
    private static final double OVERVALUATION_EXIT = 25;

    /** 右侧翻转确认: 从持仓期最低价反弹该比例视为趋势翻转。 */
    private static final double REVERSAL_BOUNCE = 0.10;

    /** 持仓期最低价跟踪（翻转确认用，随每日价格更新）。 */
    private final Map<String, Double> lowSinceEntry = new HashMap<>();
    /** 左侧档（浮亏 ≥20%）已加仓的代码。 */
    private final Set<String> addedLeft = new HashSet<>();
    /** 右侧档（翻转确认）已加仓的代码。 */
    private final Set<String> addedRight = new HashSet<>();
    /** 已执行"收益50%减半"的代码（只减一次）。 */
    private final Set<String> halved = new HashSet<>();
    /** 已执行"回撤20%错杀再减半"的代码（只减一次）。 */
    private final Set<String> halvedTwice = new HashSet<>();
    /** 已执行"回撤15%评分恶化减半"的代码（只减一次）。 */
    private final Set<String> halved15 = new HashSet<>();
    /** 已执行"估值过高减半"的代码（只减一次）。 */
    private final Set<String> halvedOval = new HashSet<>();
    /** 最近卖出价 — 重进需差价条件（卖出价跌20% 或 峰值跌30%），防止原价追回。 */
    private final Map<String, Double> exitPrice = new HashMap<>();
    /** 清仓时持仓峰值 — 峰值深回撤(≥30%)重建的基准。 */
    private final Map<String, Double> exitPeak = new HashMap<>();
    /** 重进最小差价: 现价 ≤ 卖出价 × (1−0.20)。 */
    private static final double REENTRY_DISCOUNT = 0.80;

    /** 峰值深回撤重建: 清仓后从持仓峰值下跌 ≥30% 视为超跌错杀，重新建仓。 */
    private static final double PEAK_CRASH_RATIO = 0.70;

    /** 评分双确认: 峰值回撤20%时, valueScore ≥ 此值视为错杀(减半不清仓)。 */
    private static final double PULLBACK_MISTAKE_SCORE = 50.0;

    /** 回撤15%评分门控: valueScore ≥ 此值视为洗盘(不减半, 满仓吃涨幅)。 */
    private static final double WASHOUT_SCORE = 60.0;


    public ValueStrategy(TradeParams tradeParams, TimingPolicy timingPolicy,
                         SectorRSService sectorRSService) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
        this.sectorRSService = sectorRSService;
        this.monitoringEnabled = sectorRSService != null;
        var rules = new ArrayList<ExitRule>();
        rules.add(new ExitRule.SignalReversal(tp.scoreFloor(), StockScore::valueScore));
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
        // 清理已退出持仓的跟踪状态（持仓期低点/加仓标记/减半标记）
        lowSinceEntry.keySet().removeIf(c -> !heldCodes.contains(c));
        addedLeft.removeIf(c -> !heldCodes.contains(c));
        addedRight.removeIf(c -> !heldCodes.contains(c));
        halved.removeIf(c -> !heldCodes.contains(c));
        halvedTwice.removeIf(c -> !heldCodes.contains(c));
        halved15.removeIf(c -> !heldCodes.contains(c));
        halvedOval.removeIf(c -> !heldCodes.contains(c));
        int targetCount = timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d());

        if (targetCount == 0) {
            for (Position pos : holdings)
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    String.format("择时空仓 评分%.0f", snapshot.timingScore())));
        } else {
            // 出场：ExitRule 列表 + 价值特有逻辑
            for (Position pos : holdings) {
                var score = findScore(pos.code(), todayRanked);

                // 个股整体收益(相对成本) ≥50% → 减半落袋（锁定利润一次，剩余持有吃后续涨幅）
                if (!halved.contains(pos.code())
                        && tp.takeProfit() > 0 && pos.returnPct() >= tp.takeProfit()) {
                    orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                        String.format("收益%.0f%%减半", pos.returnPct() * 100)));
                    halved.add(pos.code());
                    continue;
                }

                // 记录卖出价/持仓峰值 — 供"低吸差价重进"判定
                double px = snapshot.price(pos.code());
                if (px > 0) {
                    exitPrice.put(pos.code(), px);
                    if (pos.peakPrice() > 0) exitPeak.put(pos.code(), pos.peakPrice());
                }

                // 峰值回撤 15% 评分门控 (组合级 15% 减半已移交本层, 组合级仅 30% 兜底):
                // valueScore ≥60 → 洗盘(价值未变) → 不减半, 满仓吃涨幅;
                // valueScore <60 → 评分恶化 → 减半落袋; 评分缺失 → 不减半(保守)
                if (pos.peakPrice() > 0) {
                    double dd = px > 0 ? px / pos.peakPrice() - 1 : 0;
                    if (dd <= -0.15 && dd > -0.20 && score.isPresent()
                            && !halved15.contains(pos.code())) {
                        double vs = score.get().valueScore();
                        if (vs < WASHOUT_SCORE) {
                            orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                                String.format("回撤15%%评分%.0f<60 减半", vs)));
                            halved15.add(pos.code());
                            continue;
                        }
                        // vs >= 60: 洗盘, 不减半 — 满仓穿越, 吃满后续涨幅
                    }
                }

                // 峰值回撤 20% 评分双确认 (组合级 20% 清仓已移交本层, 组合级仅 35% 兜底):
                // valueScore ≥50 → 错杀(洗盘) → 再减半留底仓, 不清仓;
                // valueScore <50 → 真跌 → 清仓;
                // 评分缺失(不在选股池) → 不确认, 不清仓 (留给组合级 35% 兜底)
                if (pos.peakPrice() > 0) {
                    double dd = px > 0 ? px / pos.peakPrice() - 1 : 0;
                    if (dd <= -0.20 && dd > -0.35 && score.isPresent()) {
                        double vs = score.get().valueScore();
                        if (vs >= PULLBACK_MISTAKE_SCORE && !halvedTwice.contains(pos.code())) {
                            orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                                String.format("回撤20%%错杀 价值%.0f 再减半", vs)));
                            halvedTwice.add(pos.code());
                            continue;
                        }
                        if (vs < PULLBACK_MISTAKE_SCORE) {
                            orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                                String.format("回撤清仓 价值%.0f<50 真跌", vs)));
                            continue;
                        }
                    }
                }

                // 通用出场规则
                boolean ruleExited = false;
                for (var rule : exitRules) {
                    var exit = rule.check(pos, score, snapshot, date);
                    if (exit.isPresent()) { orders.add(exit.get()); ruleExited = true; break; }
                }
                if (ruleExited) continue;
                if (score.isEmpty()) continue;

                // 估值过高: 估值回归完成是主升浪中段 —
                // <25 → 减半落袋一次(保留一半吃估值泡沫段涨幅, 与收益50%减半一致);
                // <10 → 极度泡沫, 清仓
                if (score.get().valuationScore() < 10) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        "估值极度泡沫: " + Math.round(score.get().valuationScore())));
                    continue;
                }
                if (score.get().valuationScore() < OVERVALUATION_EXIT
                        && !halvedOval.contains(pos.code())) {
                    orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                        String.format("估值过高%.0f减半", score.get().valuationScore())));
                    halvedOval.add(pos.code());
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
                } else if (pos.returnPct() < -0.25
                        && (pos.holdingDays(date) > 150 || fs < 30)) {
                    // 价值陷阱双确认: 亏损>25% 且 (持有超150天 或 基本面分<30) — 避免90天误杀慢回归错杀股
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("价值陷阱 亏损%.0f%% %d天 基本%.0f",
                            pos.returnPct()*100, pos.holdingDays(date), fs)));
                }
            }

            var exited = exitedCodes(orders);

            // 加仓两触发放置 — 与逆向+价值语义一致, 前提是公司无恶化:
            // 左侧: 从建仓位置下跌 ≥20% (经营无碍只因错杀, 越跌越买)
            // 右侧: 从持仓期最低价反弹 ≥10% (趋势翻转确认后加仓)
            // 两档各自最多加一次; 需 valueScore ≥ addScoreMin 且 fundamentalScore ≥ scoreFloor (无恶化)
            if (tp.addDrawdown() < 0) {
                double nav = nav(holdings, availableCash);
                for (Position pos : holdings) {
                    if (exited.contains(pos.code())) continue;
                    double price = snapshot.price(pos.code());
                    if (price <= 0) continue;
                    // 更新持仓期最低价
                    lowSinceEntry.merge(pos.code(), price, Math::min);
                    double dd = pos.returnPct();
                    double low = lowSinceEntry.getOrDefault(pos.code(), price);
                    // 左侧触发: 建仓位置跌 ≥20% (经营无碍只因错杀, 越跌越买)
                    boolean leftSide = dd <= tp.addDrawdown();
                    boolean rightSide = price >= low * (1 + REVERSAL_BOUNCE);        // 右侧: 低点反弹 ≥10%
                    if ((!leftSide && !rightSide)
                        || (leftSide && addedLeft.contains(pos.code()))
                        || (rightSide && addedRight.contains(pos.code()))) continue;
                    var score = findScore(pos.code(), todayRanked);
                    // 公司无恶化 + 价值仍在: 基本面分未破位且价值分达标
                    if (score.isEmpty()
                        || score.get().valueScore() < tp.addScoreMin()
                        || score.get().fundamentalScore() < tp.scoreFloor()) continue;
                    // 补仓量 = 单票目标上限 × addRatio (默认 20%×50%=10%净值/档)
                    int lots = (int) Math.max(1,
                        Math.floor(nav * (tp.singleMaxPct() / 100.0) * tp.addRatio() / price / 100));
                    String trigger = leftSide
                        ? String.format("左侧加仓 建仓位跌%.0f%%%s", dd * 100, pos.peakPrice() > 0 && price <= pos.peakPrice() * PEAK_CRASH_RATIO && dd > tp.addDrawdown() ? " 峰值-30%重建" : "")
                        : String.format("右侧翻转加仓 低点反弹%.0f%%", (price / low - 1) * 100);
                    orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, 0, trigger, lots));
                    if (leftSide) addedLeft.add(pos.code()); else addedRight.add(pos.code());
                }
            }

            // 入场
            int maxHold = Math.min(tp.holdCount(), targetCount);
            int slots = maxHold - (int) holdings.stream().filter(p -> !exited.contains(p.code())).count();
            for (StockScore s : todayRanked) {
                if (slots <= 0) break;
                // 已持有不重复买
                if (heldCodes.contains(s.code())) continue;
                if (s.valueScore() >= tp.entryValueMin() && s.fundamentalScore() >= tp.entryFundMin()
                        && s.valuationScore() >= OVERVALUATION_EXIT + 30) {
                    double price = snapshot.price(s.code());
                    if (price <= 0) continue;
                    // 卖出过的股票重进判定 — 仅低吸差价条件 (不追高):
                    // 现价 ≤ 卖出价×80% 或 ≤ 持仓峰值×70%
                    Double prevExit = exitPrice.get(s.code());
                    Double prevPeak = exitPeak.get(s.code());
                    if (prevExit != null || prevPeak != null) {
                        boolean discounted = prevExit != null && price <= prevExit * REENTRY_DISCOUNT;
                        boolean peakCrash = prevPeak != null && prevPeak > 0
                            && price <= prevPeak * PEAK_CRASH_RATIO;
                        if (!discounted && !peakCrash) continue;
                    }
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
                    exitPrice.remove(s.code()); exitPeak.remove(s.code()); // 已重进，差价约束解除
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
