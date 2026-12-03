package com.jujin.harness.strategy.aigu;

import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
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
import com.jujin.harness.strategy.policy.ExitRule;
import com.jujin.harness.strategy.policy.RiskBudget;
import com.jujin.harness.strategy.policy.TimingPolicy;
import com.jujin.harness.strategy.policy.TradingStrategy;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Logger;

/**
 * 艾古单引擎 — 生产 preset（旧 aigu）与研究 preset（旧 aigu2）共用同一套决策骨架。
 *
 * <p>规则判定仍由 {@link AiguFramework} 单源提供；本类只负责策略 policy：
 * 候选扫描顺序、排序来源、出场组合、仓位/风险预算、连亏暂停等。
 *
 * <p>行为兼容优先级：两个 preset 默认行为必须与重构前逐笔一致；
 * 新增“合并优势”必须新增显式 policy，不得直接改 preset 默认。
 */
public final class AiguEngine implements TradingStrategy {

    private static final Logger LOG = Logger.getLogger(AiguEngine.class.getName());

    public static final int MIN_TRIGGERED_CANDIDATES = 5;
    public static final String ETS_RANK_WEIGHT_KEY = "ets.rankWeight";
    public static final String ETS_CONFIDENCE_WEIGHT_KEY = "ets.confidenceWeight";
    public static final double ETS_RANK_WEIGHT_DEFAULT = 0.4;
    public static final double ETS_CONFIDENCE_WEIGHT_DEFAULT = 0.6;

    public static final String PHASE2_OVERHEAD_KEY = "aigu.phase2.overheadCaution";
    public static final String PHASE2_WEAK_REGIME_KEY = "aigu.phase2.weakRegimeMax";
    public static final String PHASE2_WEAK_TIMING_KEY = "aigu.phase2.weakTimingBelow";
    public static final String TIMING_FLOOR_KEY = "aigu.timingFloor";
    public static final String MIN_BREADTH_KEY = "aigu.minBreadth";
    public static final String CAPITULATION_R2_KEY = "aigu.capitulation.r2";
    public static final String CAPITULATION_BREADTH_KEY = "aigu.capitulation.breadth";
    public static final String CAPITULATION_SCAN_KEY = "aigu.capitulation.scanTopN";
    public static final String ALLOWED_RULES_KEY = "aigu.rules";
    public static final String RULE_BONUS_KEY = "aigu.ruleBonus";
    public static final String WEAK_TIMING_HALF_KEY = "aigu.entry.weakTimingHalfBelow";
    public static final String REGIME0_RISK_KEY = "aigu.regime0.risk";
    public static final String REGIME0_TRAIL_KEY = "aigu.regime0.trailPct";
    public static final String REGIME0_TIMESTOP_KEY = "aigu.regime0.timeStopDays";
    public static final String REGIME0_FLOOR_KEY = "aigu.regime0.profitFloor";
    public static final String RISK_BUDGET_KEY = "aigu.riskbudget.enabled";
    public static final String RISK_BUDGET_WARN_DD_KEY = "aigu.riskbudget.warnDrawdown";
    public static final String RISK_BUDGET_SEVERE_DD_KEY = "aigu.riskbudget.severeDrawdown";
    public static final String RISK_BUDGET_WARN_SCALE_KEY = "aigu.riskbudget.warnScale";
    public static final String RISK_BUDGET_SEVERE_SCALE_KEY = "aigu.riskbudget.severeScale";

    public static final String RESEARCH_EXIT_VETO_KEY = "aigu2.exitVeto";
    public static final String SEGMENTED_TRIMS_KEY = "aigu.trims.enabled";
    public static final String RESEARCH_RISK_BUDGET_KEY = "aigu2.riskbudget.enabled";
    public static final String RESEARCH_RISK_WARN_DD_KEY = "aigu2.riskbudget.warnDrawdown";
    public static final String RESEARCH_RISK_SEVERE_DD_KEY = "aigu2.riskbudget.severeDrawdown";
    public static final String RESEARCH_RISK_WARN_SCALE_KEY = "aigu2.riskbudget.warnScale";
    public static final String RESEARCH_RISK_SEVERE_SCALE_KEY = "aigu2.riskbudget.severeScale";

    private final AiguPolicy policy;
    private final AiguTradeParams tp;
    private final TimingPolicy timing;
    private final KLineStore klineStore;
    private final List<ExitRule> exitRules;
    private final AiguFramework aigu;
    private final AiguFramework aiguWeak;
    private final ScoringProfile def = ScoringProfile.AIGU;

    private final Map<String, Double> peakPx = new HashMap<>();
    private final Map<String, List<KLineBar>> barCache = new HashMap<>();
    private final Map<String, Double> trackCost = new HashMap<>();
    private final Map<String, Double> trackLastPx = new HashMap<>();
    private int consecLosses;
    private LocalDate pauseUntil;
    private final Set<String> trimmed30 = new HashSet<>();
    private final Set<String> trimmed60 = new HashSet<>();
    private double peakNav;

    public AiguEngine(AiguPolicy policy, TimingPolicy timing, KLineStore klineStore) {
        this.policy = policy;
        this.tp = policy.params();
        this.timing = timing;
        this.klineStore = klineStore;
        this.exitRules = policy.momentumExit()
            ? List.of(new ExitRule.SignalReversal(30, StockScore::momentumScore))
            : List.of();
        this.aigu = new AiguFramework(policy.framework());
        this.aiguWeak = policy.weakFramework() == null
            ? null : new AiguFramework(policy.weakFramework());
        LOG.info("AIGU 引擎初始化: preset=" + policy.id()
            + ", researchFlow=" + policy.researchFlow()
            + ", momentumExit=" + policy.momentumExit()
            + ", lossPause=" + policy.lossPause()
            + ", riskBudget=" + policy.riskBudget()
            + ", frameworkExitVeto=" + policy.frameworkExitVeto()
            + ", researchExitVeto=" + policy.researchExitVeto());
    }

    @Override public String strategyId() { return policy.id(); }

    @Override public double score(StockFactors factors) { return def.score(factors); }

    @Override public boolean applyIndustryNormalization() { return false; }

    @Override public boolean excludeBse() { return true; }

    @Override public boolean gatesPass(List<String> fundLines) {
        return GateRules.momentumQualityPass(fundLines);
    }

    // ── 纯函数（保留旧测试可见性）────────────────────────────────

    public static double composeEts(double baseScore, double confidence,
                             double rankWeight, double confidenceWeight) {
        return baseScore * rankWeight + confidence * confidenceWeight;
    }

    public static double riskBudgetScale(double drawdown, double warnDd, double severeDd,
                                  double warnScale, double severeScale) {
        return RiskBudget.scale(drawdown, warnDd, severeDd, warnScale, severeScale);
    }

    static boolean regime0TrailHit(double returnPct, double peak, double px, double trailPct) {
        return returnPct > 0 && peak > 0 && trailPct > 0 && px <= peak * (1 - trailPct);
    }

    static double weakTimingScale(double timingScore, double halfBelow) {
        return halfBelow > 0 && timingScore < halfBelow ? 0.5 : 1.0;
    }

    /** 保持旧键位：aigu.ets.rankWeight / aigu2.ets.rankWeight。 */
    private double etsRankWeight() {
        return CalibrationSettings.num(policy.etsPrefix() + "." + ETS_RANK_WEIGHT_KEY,
            ETS_RANK_WEIGHT_DEFAULT);
    }

    private double etsConfidenceWeight() {
        return CalibrationSettings.num(policy.etsPrefix() + "." + ETS_CONFIDENCE_WEIGHT_KEY,
            ETS_CONFIDENCE_WEIGHT_DEFAULT);
    }

    static AiguConfig aigu2Config(AiguConfig base) {
        var f = base.filters();
        return new AiguConfig(base.primitives(), base.rules(),
            new AiguConfig.Filters(
                f.minBars(), f.distributionVeto(), f.accelTopVeto(), f.bearishStrikeVeto(),
                f.overheadVeto(), f.overheadNearPct(), f.overheadShareMin(),
                false, false,
                false,
                false, false, false),
            base.extraTriggers());
    }

    public static AiguSignal.AiguRule researchExitRule(AiguAssessment a) {
        for (var v : a.vetoes()) {
            if (v.rule() == AiguSignal.AiguRule.DISTRIBUTION_DAY
                    || v.rule() == AiguSignal.AiguRule.BEARISH_STRIKE) {
                return v.rule();
            }
        }
        return null;
    }

    // ── 评估 ───────────────────────────────────────────────────

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                List<Position> holdings, double availableCash,
                                List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        double navNow = nav(holdings, availableCash);
        if (policy.riskBudget()) peakNav = Math.max(peakNav, navNow);
        double portfolioDrawdown = policy.riskBudget() && peakNav > 0
            ? Math.max(0, 1 - navNow / peakNav) : 0;

        boolean weakDay = aiguWeak != null
            && (snapshot.trendRegime() <= policy.phase2WeakRegimeMax()
                || snapshot.timingScore() < policy.phase2WeakTimingBelow());
        AiguFramework fw = weakDay ? aiguWeak : aigu;

        var heldCodes = holdingCodes(holdings);
        if (policy.trimRetainHeld()) {
            trimmed30.retainAll(heldCodes);
            trimmed60.retainAll(heldCodes);
        }
        if (policy.regime0Risk()) peakPx.keySet().retainAll(heldCodes);

        // ── 出场 ──────────────────────────────────────────────
        for (Position pos : holdings) {
            boolean ruleExited = false;
            if (policy.momentumExit()) {
                var score = findScore(pos.code(), todayRanked);
                for (var rule : exitRules) {
                    var exit = rule.check(pos, score, snapshot, date);
                    var e = exit.orElse(null);
                    if (e != null) {
                        orders.add(e);
                        ruleExited = true;
                        break;
                    }
                }
            }
            if (ruleExited) continue;

            if (policy.regime0Risk()) {
                double px = pos.currentPrice();
                if (px <= 0) {
                    try { px = snapshot.price(pos.code()); } catch (Exception ignored) { px = 0; }
                }
                if (px > 0) {
                    double peak = Math.max(peakPx.getOrDefault(pos.code(), pos.avgCost()), px);
                    peakPx.put(pos.code(), peak);
                    if (snapshot.trendRegime() == 0) {
                        double ret = pos.returnPct();
                        if (regime0TrailHit(ret, peak, px, policy.regime0TrailPct())) {
                            orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                                "弱市移动止盈 峰值回撤"
                                    + Math.round((1 - px / peak) * 1000) / 10.0 + "%"));
                            continue;
                        }
                        if (pos.holdingDays(date) > policy.regime0TimeStopDays()
                                && ret < policy.regime0ProfitFloor()) {
                            orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                                "弱市提前离场 " + pos.holdingDays(date) + "天 收益"
                                    + Math.round(ret * 1000) / 10.0 + "%"));
                            continue;
                        }
                    }
                }
            }

            if (policy.frameworkExitVeto() || policy.frameworkExitShort()) {
                List<KLineBar> heldBars = barsThrough(pos.code(), date);
                if (heldBars != null && heldBars.size() >= 80) {
                    var heldAssessment = fw.evaluate(heldBars);
                    if (heldAssessment.exitSignal()) {
                        orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                            "AIGU 否决离场: " + heldAssessment.exitReason()));
                        continue;
                    }
                }
            }

            if (policy.researchFlow() && policy.researchExitVeto()) {
                List<KLineBar> heldBars = barsThrough(pos.code(), date);
                if (heldBars != null && heldBars.size() >= 80) {
                    var heldAssessment = fw.evaluate(heldBars);
                    var rule = researchExitRule(heldAssessment);
                    if (rule != null) {
                        orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                            "AIGU2 否决离场: " + rule.label()));
                        continue;
                    }
                }
            }

            double ret = pos.returnPct();
            if (policy.researchFlow()) {
                // aigu2 原顺序：先分段止盈，未触发时才看时间止损
                if (policy.segmentedTakeProfit() && ret >= 0.20 && trimmed60.add(pos.code())) {
                    orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                        "AIGU2 分段止盈 +20%减半"));
                } else if (policy.segmentedTakeProfit() && ret >= 0.10
                        && trimmed30.add(pos.code())) {
                    orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 1.0 / 3,
                        "AIGU2 分段止盈 +10%减1/3"));
                } else if (pos.holdingDays(date) > tp.maxHoldingCalendarDays()
                        && ret < 0.03) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                        "AIGU2 时间止损 " + pos.holdingDays(date) + "天"));
                }
            } else {
                if (pos.holdingDays(date) > tp.maxHoldingCalendarDays() && ret < 0.03) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                        "时间止损 " + pos.holdingDays(date) + "天 收益"
                            + Math.round(ret * 1000) / 10.0 + "%"));
                    continue;
                }
                if (policy.segmentedTakeProfit()) {
                    if (ret >= 0.20 && trimmed60.add(pos.code())) {
                        orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                            "分段止盈 +20%减半(累计锁定2/3)"));
                    } else if (ret >= 0.10 && trimmed30.add(pos.code())) {
                        orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 1.0 / 3,
                            "分段止盈 +10%减1/3锁定"));
                    }
                }
            }
        }

        var exited = exitedCodes(orders);

        if (policy.lossPause()) {
            updateLossTracking(holdings, snapshot, date);
            if (pauseUntil != null && !date.isAfter(pauseUntil)) return orders;
        }

        // ── 候选/门禁：researchFlow 单次扫描；production 保留两遍扫描 ──
        if (policy.researchFlow()) {
            return researchDay(date, snapshot, holdings, navNow, portfolioDrawdown,
                todayRanked, fw, orders, heldCodes, exited);
        }
        return productionDay(date, snapshot, holdings, navNow, portfolioDrawdown,
            todayRanked, fw, orders, heldCodes, exited);
    }

    private List<Order> productionDay(LocalDate date, MarketSnapshot snapshot,
                                      List<Position> holdings, double navNow,
                                      double portfolioDrawdown, List<StockScore> todayRanked,
                                      AiguFramework fw, List<Order> orders,
                                      Set<String> heldCodes, Set<String> exited) {
        int triggeredBreadth = triggeredCount(date, todayRanked, tp.scanTopN(), fw);
        boolean capitulation = policy.capitulationR2()
            && snapshot.timingScore() < policy.timingFloor()
            && triggeredBreadth >= policy.capitulationBreadth();
        if (!capitulation && (snapshot.trendRegime() < 1
                || snapshot.timingScore() < policy.timingFloor()
                || !snapshot.fallback().benchmarkMa200Rising(date))) {
            LOG.info("门禁诊断@" + date + " 市况拦: regime=" + snapshot.trendRegime()
                + " timing=" + Math.round(snapshot.timingScore())
                + " ma200Rising=" + snapshot.fallback().benchmarkMa200Rising(date)
                + " 触发广度=" + triggeredBreadth + "/" + policy.minTriggeredBreadth());
            return orders;
        }
        if (!capitulation && triggeredBreadth < policy.minTriggeredBreadth()) {
            LOG.info("门禁诊断@" + date + " 广度拦: regime=2 timing≥40"
                + " 触发广度=" + triggeredBreadth + "/" + policy.minTriggeredBreadth());
            return orders;
        }
        if (capitulation) {
            LOG.info("投降式例外@" + date + " timing=" + Math.round(snapshot.timingScore())
                + " breadth=" + triggeredBreadth + " 只放行 R2");
        }
        int targetCount = Math.min(tp.holdCount(),
            Math.max(timing.targetCount(snapshot.timingScore(),
                snapshot.benchmarkDrawdown60d()), 3));
        int slots = targetCount - (int) holdings.stream()
            .filter(p -> !exited.contains(p.code())).count();
        if (slots <= 0) return orders;
        var candidates = new ArrayList<Candidate>();
        int scanLimit = capitulation
            ? Math.max(tp.scanTopN(), policy.capitulationScanTopN()) : tp.scanTopN();
        int scanned = 0, triggered = 0;
        var vetoHist = new TreeMap<String, Integer>();
        boolean diag = Boolean.getBoolean("aigu.diag");
        for (StockScore s : todayRanked) {
            if (scanned >= scanLimit) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            scanned++;
            List<KLineBar> bars = barsThrough(s.code(), date);
            if (bars == null || bars.size() < 80) continue;
            AiguAssessment assessment = fw.evaluate(bars);
            if (!assessment.triggered()) {
                if (diag && assessment.context().valid()) {
                    for (var v : assessment.vetoes()) vetoHist.merge(v.rule().name(), 1, Integer::sum);
                    for (var v : assessment.shortSignals()) vetoHist.merge(v.rule().name(), 1, Integer::sum);
                    if (assessment.vetoes().isEmpty() && assessment.shortSignals().isEmpty()) {
                        vetoHist.merge("NO_SIGNAL", 1, Integer::sum);
                    }
                }
                continue;
            }
            triggered++;
            if (!policy.allowedRules().isEmpty()
                    && assessment.triggers().stream()
                        .noneMatch(t -> policy.allowedRules().contains(t.rule()))) continue;
            if (capitulation && !assessment.hasRule(AiguSignal.AiguRule.R2_BULL_REVERSAL)) continue;
            if (assessment.confidence() < policy.minSignalConfidence()) continue;
            double price = snapshot.price(s.code());
            if (price <= 0) continue;
            double baseScore = s.compositeFor(def.id());
            double entryTimingScore = composeEts(baseScore, assessment.entryTimingScore(),
                etsRankWeight(),
                etsConfidenceWeight());
            if (policy.ruleBonus() != 0
                    && (assessment.hasRule(AiguSignal.AiguRule.R2_BULL_REVERSAL)
                        || assessment.hasRule(AiguSignal.AiguRule.R8_HEALTHY_EXHAUST))) {
                entryTimingScore += policy.ruleBonus();
            }
            candidates.add(new Candidate(s, assessment, price, entryTimingScore));
        }
        if (diag && candidates.isEmpty() && slots > 0) {
            LOG.info("候选诊断@" + date + " 扫描=" + scanned + " 触发=" + triggered
                + " 否决=" + vetoHist);
        }
        return enter(date, snapshot, navNow, portfolioDrawdown, slots, candidates, orders, heldCodes);
    }

    private List<Order> researchDay(LocalDate date, MarketSnapshot snapshot,
                                    List<Position> holdings, double navNow,
                                    double portfolioDrawdown, List<StockScore> todayRanked,
                                    AiguFramework fw, List<Order> orders,
                                    Set<String> heldCodes, Set<String> exited) {
        int scanned = 0, triggeredBreadth = 0;
        var candidates = new ArrayList<Candidate>();
        for (StockScore s : todayRanked) {
            if (scanned >= tp.scanTopN()) break;
            scanned++;
            List<KLineBar> bars = barsThrough(s.code(), date);
            if (bars == null || bars.size() < 80) continue;
            AiguAssessment a = fw.evaluate(bars);
            if (!a.triggered()) continue;
            triggeredBreadth++;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (!a.vetoes().isEmpty()) continue;
            if (a.confidence() < policy.minSignalConfidence()) continue;
            double price = snapshot.price(s.code());
            if (price <= 0) continue;
            double entryScore = composeEts(s.aiguScore(), a.confidence(),
                etsRankWeight(),
                etsConfidenceWeight());
            candidates.add(new Candidate(s, a, price, entryScore));
        }
        if (snapshot.trendRegime() < 1 || snapshot.timingScore() < policy.timingFloor()
                || !snapshot.fallback().benchmarkMa200Rising(date)) {
            LOG.info("AIGU2 门禁@" + date + " 市况拦: regime=" + snapshot.trendRegime()
                + " timing=" + Math.round(snapshot.timingScore())
                + " 广度=" + triggeredBreadth);
            return orders;
        }
        if (triggeredBreadth < policy.minTriggeredBreadth()) {
            LOG.info("AIGU2 门禁@" + date + " 广度拦: " + triggeredBreadth
                + "/" + policy.minTriggeredBreadth());
            return orders;
        }
        int targetCount = Math.min(tp.holdCount(),
            Math.max(timing.targetCount(snapshot.timingScore(),
                snapshot.benchmarkDrawdown60d()), 3));
        int slots = targetCount - (int) holdings.stream()
            .filter(p -> !exited.contains(p.code())).count();
        if (slots <= 0) return orders;
        return enter(date, snapshot, navNow, portfolioDrawdown, slots, candidates, orders, heldCodes);
    }

    private List<Order> enter(LocalDate date, MarketSnapshot snapshot, double navNow,
                              double portfolioDrawdown, int slots, List<Candidate> candidates,
                              List<Order> orders, Set<String> heldCodes) {
        if (candidates.isEmpty()) return orders;
        candidates.sort((a, b) -> Double.compare(b.entryScore, a.entryScore));
        double riskScale = policy.riskBudget()
            ? riskBudgetScale(portfolioDrawdown, policy.riskWarnDd(), policy.riskSevereDd(),
                policy.riskWarnScale(), policy.riskSevereScale())
            : 1.0;
        for (var cand : candidates) {
            if (slots <= 0) break;
            double entryPct = tp.firstEntryPct();
            if (BacktestPortfolio.isWideSwingCode(cand.score().code())) entryPct *= 0.5;
            entryPct *= EntrySizing.scaleFor(cand.entryScore());
            if (policy.weakTimingHalf()) {
                entryPct *= weakTimingScale(snapshot.timingScore(), policy.weakTimingHalfBelow());
            }
            if (riskScale < 1.0) entryPct *= riskScale;
            int lots = (int) Math.max(1, Math.floor(
                navNow * entryPct / cand.price() / 100));
            String tag = policy.researchFlow() ? "AIGU2 " : "AIGU ";
            orders.add(new Order.Enter(cand.score().code(), cand.score().name(),
                lots * 100 * cand.price(), cand.price(),
                tag + cand.assessment().describe() + " 评分=" + Math.round(cand.entryScore),
                (int) cand.entryScore, lots));
            heldCodes.add(cand.score().code());
            slots--;
        }
        if (riskScale < 1.0 && !orders.isEmpty()) {
            LOG.info("AIGU 风险预算@" + date + " 组合回撤="
                + Math.round(portfolioDrawdown * 1000) / 10.0 + "% ×" + riskScale);
        }
        return orders;
    }

    private int triggeredCount(LocalDate date, List<StockScore> todayRanked, int scanTopN,
                               AiguFramework framework) {
        int scanned = 0, triggered = 0;
        for (StockScore s : todayRanked) {
            if (scanned >= scanTopN) break;
            scanned++;
            List<KLineBar> bars = barsThrough(s.code(), date);
            if (bars == null || bars.size() < 80) continue;
            if (framework.evaluate(bars).triggered()) triggered++;
        }
        return triggered;
    }

    private record Candidate(StockScore score, AiguAssessment assessment,
                             double price, double entryScore) {}

    private void updateLossTracking(List<Position> holdings, MarketSnapshot snapshot, LocalDate date) {
        var held = new HashSet<String>();
        for (Position pos : holdings) {
            held.add(pos.code());
            trackCost.put(pos.code(), pos.avgCost());
            double px;
            try { px = snapshot.price(pos.code()); } catch (Exception ignored) { px = 0; }
            if (px > 0) trackLastPx.put(pos.code(), px);
            else if (pos.currentPrice() > 0 && !trackLastPx.containsKey(pos.code()))
                trackLastPx.put(pos.code(), pos.currentPrice());
        }
        for (String code : new ArrayList<>(trackCost.keySet())) {
            if (held.contains(code)) continue;
            double cost = trackCost.remove(code);
            double px = 0;
            try { px = snapshot.price(code); } catch (Exception ignored) { }
            if (px <= 0) {
                Double lp = trackLastPx.get(code);
                px = lp != null ? lp : 0;
            }
            trackLastPx.remove(code);
            trimmed30.remove(code);
            trimmed60.remove(code);
            if (px > 0 && cost > 0) {
                if (px / cost - 1 < 0) {
                    consecLosses++;
                    if (consecLosses >= 3) {
                        pauseUntil = date.plusDays(7);
                        consecLosses = 0;
                    }
                } else {
                    consecLosses = 0;
                }
            }
        }
    }

    private List<KLineBar> barsThrough(String code, LocalDate date) {
        var cached = barCache.get(code);
        if (cached == null || cached.isEmpty()
                || cached.get(cached.size() - 1).date().isBefore(date.minusDays(7))) {
            try {
                var fresh = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                    date.minusDays(460), date.plusDays(10), KLineStore.ADJUST_QFQ);
                if (fresh != null && !fresh.isEmpty()) {
                    barCache.put(code, fresh);
                    cached = fresh;
                }
            } catch (RuntimeException e) {
                // 复权因子覆盖缺口（个股因子表晚于 K 线）——跳过该股，不终止整轮回测。
                LOG.warning("AIGU 复权K线跳过 " + code + " @" + date + ": " + e.getMessage());
                return null;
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
        for (Order o : orders) if (o instanceof Order.Exit x) s.add(x.code());
        return s;
    }
}
