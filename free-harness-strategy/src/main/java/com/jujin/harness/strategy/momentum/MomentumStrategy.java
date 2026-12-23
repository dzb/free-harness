package com.jujin.harness.strategy.momentum;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;

import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.strategy.GateRules;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.ScoringProfile;
import com.jujin.harness.strategy.policy.ExitRule;
import com.jujin.harness.strategy.policy.TimingPolicy;
import com.jujin.harness.strategy.policy.TradingStrategy;
import java.time.LocalDate;
import java.util.*;

/**
 * 动量型策略 — 趋势在哪就持有多久。
 *
 * <p>出场规则通过 {@link ExitRule} 列表组合（止损/止盈/信号反转）。
 * 趋势衰减和去弱留强为动量策略特有逻辑，保留内联。
 * 入场为最小手数底仓, 加仓/止损/移动止盈由 BacktestPortfolio 统一管理。
 */
public final class MomentumStrategy implements TradingStrategy {

    private final MomentumTradeParams tp;
    private final TimingPolicy timing;

    /** 可组合的出场规则。 */
    private List<ExitRule> exitRules;

    /** 双确认(回撤+动量分)出场开关 — A+周K 探索时关闭, 由周K清仓接管。 */
    private boolean trailingStopEnabled = true;

    /**
     * 空仓后重新入场需连续 N 个交易日趋势强势(regime=2)确认。
     * 0 = 关闭(regime 转强当日即可入场, 旧行为); 默认关闭, 开启后过滤 200MA 附近反复横跳。
     */
    private int reentryConfirmTradingDays = 0;

    /** 连续强势(regime=2)交易日计数。 */
    private int strongRegimeStreak;

    /** 交易日序号 — evaluate 每次调用自增, 用于信号类出场的降频节奏。 */
    private int daySeq;

    /**
     * 熊市空仓确认天数: 趋势连续 N 个交易日非强势(regime!=2)才全部清仓。
     * 0 = 关闭(regime 转弱当日即清仓, 旧行为); 默认 3 天, 过滤 200MA 附近单日假破位,
     * 回测验证: 3日确认收益/夏普最优且不增加最大回撤。
     */
    private int bearExitConfirmTradingDays = 3;

    /** 连续弱势(regime!=2)交易日计数。 */
    private int weakRegimeStreak;

    /** 策略定义 (评分入口 score + 规范 id)。 */
    private final ScoringProfile def = ScoringProfile.MOMENTUM;

    public MomentumStrategy(MomentumParams params) {
        this.tp = params.trade();
        this.timing = params.timing();
        this.exitRules = buildRules();
    }

    /** 开关双确认出场(默认开启)。 */
    public MomentumStrategy withTrailingStop(boolean enabled) {
        this.trailingStopEnabled = enabled;
        this.exitRules = buildRules();
        return this;
    }

    /** 设置空仓后重新入场确认天数(交易日, 默认 0=关闭)。 */
    public MomentumStrategy withReentryConfirmTradingDays(int days) {
        this.reentryConfirmTradingDays = Math.max(0, days);
        return this;
    }

    /** 设置熊市空仓确认天数(交易日, 默认 3)。 */
    public MomentumStrategy withBearExitConfirmTradingDays(int days) {
        this.bearExitConfirmTradingDays = Math.max(0, days);
        return this;
    }

    private List<ExitRule> buildRules() {
        var rules = new ArrayList<ExitRule>();
        rules.add(new ExitRule.SignalReversal(tp.signalFloor(), StockScore::momentumScore));
        if (trailingStopEnabled) {
            rules.add(new ExitRule.TrailingStop(tp.trailingDrawdown(), tp.signalFloor(),
                StockScore::momentumScore));
        }
        return List.copyOf(rules);
    }

    public MomentumStrategy() {
        this(MomentumParams.defaults());
    }

    @Override public String strategyId() { return def.id(); }

    @Override public double score(StockFactors factors) { return def.score(factors); }

    /** 动量依赖周线趋势确认 — 周K跌破5周均线清仓由 ScoringSignalProvider 执行。 */
    @Override public boolean weeklyTrendConfirm() { return true; }

    /** 动量质量门禁: 盈利/收入不处于持续恶化段才入池。 */
    @Override public boolean gatesPass(List<String> fundLines) {
        return GateRules.momentumQualityPass(fundLines);
    }

    @Override public java.util.function.Predicate<com.jujin.harness.strategy.FactorPanel.Row>
            panelGate() { return row -> row.momentumGatePass(); }

    @Override public int qualityGateHistoryQuarters() { return 2; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);
        // 交易日序号: evaluate 每个交易日恰好一次, 故自增即为交易日计数。
        // 信号类出场的降频旋钮在此生效; 风险类出场(熊市空仓/硬止损)不受影响。
        int daySeq = this.daySeq++;
        int cadence = tp.rebalanceEveryDays();
        boolean signalEvalDay = cadence <= 1 || daySeq % cadence == 0;

        // 连续强势计数: regime=2 累加, 其余清零
        strongRegimeStreak = snapshot.trendRegime() == 2 ? strongRegimeStreak + 1 : 0;
        // 连续弱势计数: regime!=2 累加, 强势清零
        weakRegimeStreak = snapshot.trendRegime() == 2 ? 0 : weakRegimeStreak + 1;
        // 空仓后需连续 N 个交易日强势才重新入场; 持仓中不受限
        boolean reentryConfirmed = !holdings.isEmpty()
            || strongRegimeStreak >= reentryConfirmTradingDays;

        int targetCount = snapshot.trendRegime() == 2 ? tp.holdCount() : 0;

        // ══ 出场 ══
        if (targetCount == 0 && weakRegimeStreak >= bearExitConfirmTradingDays) {
            for (Position pos : holdings)
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL, "熊市空仓"));
        } else if (targetCount > 0 || weakRegimeStreak < bearExitConfirmTradingDays) {
            // 弱势确认期内仍按持仓处理: 个股信号反转/双确认照常生效, 只是不因大盘假破位批量清仓
            // 去弱留强：砍掉动量最低的 (信号类出场, 受降频节奏约束)
            if (tp.weakCutCount() > 0 && signalEvalDay) {
                var mature = new ArrayList<Position>();
                for (var pos : holdings) {
                    if (exitedCodes(orders).contains(pos.code())) continue;
                    // 交易日口径(注释即语义): 自然日 holdingDays 会把周末算进去
                    int heldTradingDays = countTradingDays(pos.entryDate(), date);
                    if (tp.minHoldingTradingDays() > 0 && heldTradingDays < tp.minHoldingTradingDays()) continue;
                    if (tp.confirmTradingDays() > 0 && heldTradingDays < tp.confirmTradingDays()) continue;
                    mature.add(pos);
                }
                if (mature.size() > tp.holdCount() / 2) {
                    mature.sort((a, b) -> Double.compare(
                        findScore(a.code(), todayRanked).map(s -> s.momentumScore()).orElse(0.0),
                        findScore(b.code(), todayRanked).map(s -> s.momentumScore()).orElse(0.0)));
                    int cut = Math.min(tp.weakCutCount(), mature.size());
                    for (int i = 0; i < cut; i++) {
                        var sv = findScore(mature.get(i).code(), todayRanked).orElse(null);
                        if (sv != null && sv.momentumScore() < tp.signalFloor()) {
                            orders.add(new Order.Exit(mature.get(i).code(), ExitReason.SIGNAL_REVERSAL,
                                "去弱留强 " + Math.round(sv.momentumScore())));
                        }
                    }
                }
            }

            // 通过 ExitRule 列表评估出场 (信号类, 受降频节奏约束)
            for (Position pos : holdings) {
                if (!signalEvalDay) break;
                if (exitedCodes(orders).contains(pos.code())) continue;
                if (tp.minHoldingTradingDays() > 0
                        && countTradingDays(pos.entryDate(), date) < tp.minHoldingTradingDays()) continue;
                var score = findScore(pos.code(), todayRanked);
                for (var rule : exitRules) {
                    var exit = rule.check(pos, score, snapshot, date);
                    var e = exit.orElse(null); if (e != null) { orders.add(e); break; }
                }
            }
        }

        var exited = exitedCodes(orders);

        // ══ 入场 ══
        int slots = targetCount - (int) holdings.stream().filter(p -> !exited.contains(p.code())).count();
        for (StockScore s : todayRanked) {
            if (!reentryConfirmed) break;
            if (slots <= 0) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (targetCount > 0 && industryRatio(s.industry(), heldCodes, todayRanked) >= 0.40) continue;
            if (s.momentumScore() >= tp.entryGate()) {
                double price = snapshot.price(s.code());
                if (price <= 0) continue;
                // 首仓按组合净值比例定手数(同 GarpStrategy.targetLots 口径),
                // 不再退回 1 手底仓 —— 后者使中位总仓位仅 17.5%, 结构性吃不到趋势。
                int lots = entryLots(holdings, availableCash, price);
                double intendedCash = lots * 100 * price;
                orders.add(new Order.Enter(s.code(), s.name(), intendedCash, price,
                    String.format("动量%.0f", s.momentumScore()), (int)s.momentumScore(), lots));
                heldCodes.add(s.code());
                slots--;
            }
        }
        return orders;
    }

    /** 单票首仓手数 = 组合净值 × entryWeightPct% ÷ 价格, 至少 1 手。 */
    private int entryLots(List<Position> holdings, double availableCash, double price) {
        double nav = availableCash + holdings.stream().mapToDouble(Position::marketValue).sum();
        return (int) Math.max(1,
            Math.floor(nav * (tp.entryWeightPct() / 100.0) / price / 100));
    }

    private static double industryRatio(String industry, Set<String> heldCodes, List<StockScore> ranked) {
        if (industry == null || industry.isEmpty() || heldCodes.isEmpty()) return 0;
        long same = heldCodes.stream().filter(c ->
            ranked.stream().anyMatch(s -> s.code().equals(c) && industry.equals(s.industry()))).count();
        return (double) same / Math.max(1, heldCodes.size());
    }

    private static Optional<StockScore> findScore(String code, List<StockScore> ranked) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst();
    }

    /** 两日期间交易日计数（含首尾交易日，与 GarpStrategy 同口径）。 */
    private static int countTradingDays(LocalDate from, LocalDate to) {
        int count = 0;
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) count++;
            d = d.plusDays(1);
        }
        return count;
    }

    private static Set<String> exitedCodes(List<Order> orders) {
        var s = new HashSet<String>();
        for (Order o : orders) if (o instanceof Order.Exit x) s.add(x.code());
        return s;
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }
}
