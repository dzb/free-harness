package com.jujin.harness.strategy.aigu2;

import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.market.CalibrationSettings;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.indicator.AiguAssessment;
import com.jujin.harness.market.indicator.AiguConfig;
import com.jujin.harness.market.indicator.AiguFramework;
import com.jujin.harness.market.indicator.AiguSignal;
import com.jujin.harness.market.indicator.EntrySizing;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.GateRules;
import com.jujin.harness.strategy.ScoringProfile;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.policy.RiskBudget;
import com.jujin.harness.strategy.policy.TimingPolicy;
import com.jujin.harness.strategy.policy.TradingStrategy;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * 艾古2 — 按框架做的新策略，不再沿用旧 aigu 的 ETS 排名混合与弱市补丁。
 *
 * <p>决策流：
 * <ol>
 *   <li>候选按**框架置信度**排序（因子综合分只用于预排序/扫描窗口）</li>
 *   <li>新开仓受**组合回撤风险预算**约束（只缩仓位，不否决策略机会）</li>
 *   <li>持仓退出 = 框架否决（出货日/空头逆击/R1）+ 分段止盈 + 时间止损；
 *       硬止损/移动止盈仍由组合级金字塔执行</li>
 * </ol>
 *
 * <p>保留的市况门禁：regime≥1、timing≥40、基准 200MA 上行、全市场触发广度≥5 —
 * 这些是策略级风险前提，不属于旧实现的路径依赖。
 */
public final class Aigu2Strategy implements TradingStrategy {

    private static final Logger LOG = Logger.getLogger(Aigu2Strategy.class.getName());

    /** 市场广度下限 — 与旧 aigu 同一风险前提（单票形态是噪音，全市场广度才是确定性）。 */
    private static final int MIN_TRIGGERED_CANDIDATES = 5;

    static final String RISK_BUDGET_KEY = "aigu2.riskbudget.enabled";
    static final String RISK_BUDGET_WARN_DD_KEY = "aigu2.riskbudget.warnDrawdown";
    static final String RISK_BUDGET_SEVERE_DD_KEY = "aigu2.riskbudget.severeDrawdown";
    static final String RISK_BUDGET_WARN_SCALE_KEY = "aigu2.riskbudget.warnScale";
    static final String RISK_BUDGET_SEVERE_SCALE_KEY = "aigu2.riskbudget.severeScale";

    /**
     * 入场时机评分权重：排名分（框架因子）× w1 + 框架置信度 × w2。
     * 纯置信度排序在 2025–2026 只有 -0.18%，说明"形态置信度"不能替代因子排名；
     * aigu2 仍用 ETS 混合，但把阈值/权重暴露成 aigu2 自己的旋钮。
     */
    static final String ETS_RANK_WEIGHT_KEY = "aigu2.ets.rankWeight";
    static final String ETS_CONFIDENCE_WEIGHT_KEY = "aigu2.ets.confidenceWeight";
    /** 持仓命中出货日/空头逆击是否离场（默认关闭；首版实测砍右尾，见 docs）。 */
    static final String EXIT_VETO_KEY = "aigu2.exitVeto";
    static final double ETS_RANK_WEIGHT_DEFAULT = 0.4;
    static final double ETS_CONFIDENCE_WEIGHT_DEFAULT = 0.6;

    private final Aigu2Params params;
    private final TimingPolicy timing;
    private final KLineStore klineStore;
    private final AiguFramework framework;
    private final ScoringProfile def = ScoringProfile.AIGU;

    private final boolean exitVeto;
    private final boolean riskBudget;
    private final double riskWarnDd;
    private final double riskSevereDd;
    private final double riskWarnScale;
    private final double riskSevereScale;
    private double peakNav;

    private final Set<String> trimmed30 = new HashSet<>();
    private final Set<String> trimmed60 = new HashSet<>();
    private final Map<String, List<KLineBar>> barCache = new HashMap<>();

    public Aigu2Strategy(Aigu2Params params, TimingPolicy timing, KLineStore klineStore) {
        this.params = params;
        this.timing = timing;
        this.klineStore = klineStore;
        this.framework = new AiguFramework(aigu2Config());
        this.exitVeto = Boolean.parseBoolean(System.getProperty(EXIT_VETO_KEY, "false"));
        this.riskBudget = Boolean.parseBoolean(System.getProperty(RISK_BUDGET_KEY, "false"));
        this.riskWarnDd = CalibrationSettings.num(RISK_BUDGET_WARN_DD_KEY, 0.06);
        this.riskSevereDd = CalibrationSettings.num(RISK_BUDGET_SEVERE_DD_KEY, 0.12);
        this.riskWarnScale = CalibrationSettings.num(RISK_BUDGET_WARN_SCALE_KEY, 0.5);
        this.riskSevereScale = CalibrationSettings.num(RISK_BUDGET_SEVERE_SCALE_KEY, 0.25);
        LOG.info("AIGU2 策略初始化: riskBudget=" + riskBudget
            + (riskBudget ? " (warn=" + riskWarnDd + "/" + riskWarnScale
                + ", severe=" + riskSevereDd + "/" + riskSevereScale + ")" : "")
            + ", minConfidence=" + params.minSignalConfidence()
            + ", exitVeto=" + exitVeto + ", slots=" + params.holdCount());
    }

    /**
     * 艾古2 的框架配置：校准阈值 + 仅启用「否决离场」。
     * 不开空头镜像/风险降档/弱市档——这些在旧 aigu 的消融里都伤右尾。
     */
    static AiguConfig aigu2Config() {
        var base = AiguConfig.calibrated();
        var f = base.filters();
        return new AiguConfig(base.primitives(), base.rules(),
            new AiguConfig.Filters(
                f.minBars(), f.distributionVeto(), f.accelTopVeto(), f.bearishStrikeVeto(),
                f.overheadVeto(), f.overheadNearPct(), f.overheadShareMin(),
                false, false,
                false,   // exitSignal 不用：R1 是入场节奏否决，不是持仓离场信号
                false, false, false),
            base.extraTriggers());
    }

    /** ETS = 因子排名分×w1 + 框架置信度×w2（纯函数，便于单测）。 */
    static double composeEts(double baseScore, double confidence,
                             double rankWeight, double confidenceWeight) {
        return baseScore * rankWeight + confidence * confidenceWeight;
    }

    /** 组合回撤 → 新仓倍率（纯函数转发，便于单测）。 */
    static double riskBudgetScale(double drawdown, double warnDd, double severeDd,
                                  double warnScale, double severeScale) {
        return RiskBudget.scale(drawdown, warnDd, severeDd, warnScale, severeScale);
    }

    @Override public String strategyId() { return "aigu2"; }

    @Override public double score(StockFactors factors) { return def.score(factors); }

    @Override public boolean applyIndustryNormalization() { return false; }

    @Override public boolean excludeBse() { return true; }

    @Override public boolean gatesPass(List<String> fundLines) {
        return GateRules.momentumQualityPass(fundLines);
    }

    /**
     * 持仓离场只认「出货日」与「空头逆击」两条证据。
     * R1 震荡盘整是**入场节奏**否决：持仓已被形态确认过，再拿 R1 赶人等于把突破仓位
     * 在震荡里反复砍掉（首版 aigu2 97 次否决离场里绝大多数是 R1，收益 -4%）。
     */
    static AiguSignal.AiguRule exitVeto(AiguAssessment a) {
        for (var v : a.vetoes()) {
            if (v.rule() == AiguSignal.AiguRule.DISTRIBUTION_DAY
                    || v.rule() == AiguSignal.AiguRule.BEARISH_STRIKE) {
                return v.rule();
            }
        }
        return null;
    }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                List<Position> holdings, double availableCash,
                                List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        double navNow = nav(holdings, availableCash);
        if (riskBudget) peakNav = Math.max(peakNav, navNow);
        double drawdown = riskBudget ? RiskBudget.drawdown(peakNav, navNow) : 0;

        var heldCodes = holdingCodes(holdings);
        trimmed30.retainAll(heldCodes);
        trimmed60.retainAll(heldCodes);

        // ══ 持仓退出：框架否决 + 分段止盈 + 时间止损 ══
        for (Position pos : holdings) {
            var bars = barsThrough(pos.code(), date);
            if (exitVeto && bars != null && bars.size() >= 80) {
                var a = framework.evaluate(bars);
                var exitVeto = exitVeto(a);
                if (exitVeto != null) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        "AIGU2 否决离场: " + exitVeto.label()));
                    continue;
                }
            }
            double ret = pos.returnPct();
            if (ret >= 0.20 && trimmed60.add(pos.code())) {
                orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                    "AIGU2 分段止盈 +20%减半"));
            } else if (ret >= 0.10 && trimmed30.add(pos.code())) {
                orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 1.0 / 3,
                    "AIGU2 分段止盈 +10%减1/3"));
            } else if (pos.holdingDays(date) > params.maxHoldingCalendarDays()
                    && ret < 0.03) {
                orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                    "AIGU2 时间止损 " + pos.holdingDays(date) + "天"));
            }
        }

        var exited = exitedCodes(orders);

        // ══ 一次扫描：广度计数 + 候选收集（都是同一份 AiguAssessment）══
        int scanned = 0, triggeredBreadth = 0;
        var candidates = new ArrayList<Candidate>();
        for (StockScore s : todayRanked) {
            if (scanned >= params.scanTopN()) break;
            scanned++;
            var bars = barsThrough(s.code(), date);
            if (bars == null || bars.size() < 80) continue;
            var a = framework.evaluate(bars);
            if (!a.triggered()) continue;
            triggeredBreadth++;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            // 只看否决；空头镜像在 aigu2 关闭（短信号不阻止开仓，避免砍右尾）
            if (!a.vetoes().isEmpty()) continue;
            if (a.confidence() < params.minSignalConfidence()) continue;
            double px = snapshot.price(s.code());
            if (px <= 0) continue;
            double entryScore = composeEts(s.aiguScore(), a.confidence(),
                CalibrationSettings.num(ETS_RANK_WEIGHT_KEY, ETS_RANK_WEIGHT_DEFAULT),
                CalibrationSettings.num(ETS_CONFIDENCE_WEIGHT_KEY, ETS_CONFIDENCE_WEIGHT_DEFAULT));
            candidates.add(new Candidate(s, a, px, a.confidence(), entryScore));
        }

        // ══ 市况门禁（策略级风险前提）══
        if (snapshot.trendRegime() < 1 || snapshot.timingScore() < 40
                || !snapshot.fallback().benchmarkMa200Rising(date)) {
            LOG.info("AIGU2 门禁@" + date + " 市况拦: regime=" + snapshot.trendRegime()
                + " timing=" + Math.round(snapshot.timingScore())
                + " 广度=" + triggeredBreadth);
            return orders;
        }
        if (triggeredBreadth < MIN_TRIGGERED_CANDIDATES) {
            LOG.info("AIGU2 门禁@" + date + " 广度拦: " + triggeredBreadth
                + "/" + MIN_TRIGGERED_CANDIDATES);
            return orders;
        }

        int targetCount = Math.min(params.holdCount(),
            Math.max(timing.targetCount(snapshot.timingScore(),
                snapshot.benchmarkDrawdown60d()), 3));
        int slots = targetCount - (int) holdings.stream()
            .filter(p -> !exited.contains(p.code())).count();
        if (slots <= 0 || candidates.isEmpty()) return orders;

        candidates.sort((a, b) -> Double.compare(b.entryScore, a.entryScore));

        double riskScale = riskBudget
            ? riskBudgetScale(drawdown, riskWarnDd, riskSevereDd, riskWarnScale, riskSevereScale)
            : 1.0;
        for (var cand : candidates) {
            if (slots <= 0) break;
            double entryPct = params.firstEntryPct();
            if (com.jujin.harness.backtest.portfolio.BacktestPortfolio
                    .isWideSwingCode(cand.score().code())) {
                entryPct *= 0.5;
            }
            entryPct *= EntrySizing.scaleFor(cand.entryScore);
            entryPct *= riskScale;
            int lots = (int) Math.max(1, Math.floor(
                navNow * entryPct / cand.price() / 100));
            orders.add(new Order.Enter(cand.score().code(), cand.score().name(),
                lots * 100 * cand.price(), cand.price(),
                "AIGU2 " + cand.assessment().describe() + " 评分=" + Math.round(cand.entryScore),
                (int) cand.entryScore, lots));
            heldCodes.add(cand.score().code());
            slots--;
        }
        if (riskScale < 1.0 && !orders.isEmpty()) {
            LOG.info("AIGU2 风险预算@" + date + " 组合回撤="
                + Math.round(drawdown * 1000) / 10.0 + "% ×" + riskScale);
        }
        return orders;
    }

    private record Candidate(StockScore score, AiguAssessment assessment,
                             double price, double confidence, double entryScore) {}

    private List<KLineBar> barsThrough(String code, LocalDate date) {
        var cached = barCache.get(code);
        if (cached == null || cached.isEmpty()
                || cached.get(cached.size() - 1).date().isBefore(date.minusDays(7))) {
            var fresh = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                date.minusDays(500), date.plusDays(10), KLineStore.ADJUST_QFQ);
            if (fresh != null && !fresh.isEmpty()) {
                barCache.put(code, fresh);
                cached = fresh;
            }
        }
        if (cached == null) return null;
        var slice = new ArrayList<KLineBar>();
        for (var b : cached) {
            if (b.date().isAfter(date)) break;
            slice.add(b);
        }
        return slice;
    }

    private static double nav(List<Position> holdings, double cash) {
        return cash + holdings.stream().mapToDouble(Position::marketValue).sum();
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }

    private static Set<String> exitedCodes(List<Order> orders) {
        var s = new HashSet<String>();
        for (Order o : orders) if (o instanceof Order.Exit x) s.add(x.code());
        return s;
    }
}
