package com.jujin.harness.strategy.aigu;
import com.jujin.harness.market.indicator.AiguAssessment;
import com.jujin.harness.market.indicator.AiguConfig;
import com.jujin.harness.market.indicator.AiguFramework;
import com.jujin.harness.market.indicator.EntrySizing;
import com.jujin.harness.market.CalibrationSettings;

import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.GateRules;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.ScoringProfile;
import com.jujin.harness.strategy.policy.ExitRule;
import com.jujin.harness.strategy.policy.TimingPolicy;
import com.jujin.harness.strategy.policy.TradingStrategy;
import java.time.LocalDate;
import java.util.*;
import java.util.logging.Logger;

/**
 * 艾古策略 — 形态事件驱动(区别于因子打分)。
 *
 * <p><b>入场</b>: 候选池按艾古因子综合分预排序, 逐日扫描前 {@code scanTopN} 只,
 * 命中 R 规则触发(R2有效逆击/R3回吐完成/R4双底突破/R8缩量见底)且未被否决
 * (R1震荡放量盘整/空头逆击/出货日) → 以 firstEntryPct 首仓。
 *
 * <p><b>出场</b>(原文第六章): 严格止损 −8%; 盈利后峰值回撤15%减半/25%清仓;
 * 时间止损60日(形态未如期展开); 信号反转(动量分崩塌)退出。
 *
 * <p>理论基线: 公理四"机构=散户同一法则" — 不做基本面深筛, 仅排除亏损造假股;
 * 形态与量价结构是唯一入场依据。
 */
public final class AiguStrategy implements TradingStrategy {

    /** 门禁诊断日志 — 每个调仓日记录被哪一层拦下/放行, 用于标定与答疑。 */
    private static final Logger LOG = Logger.getLogger(AiguStrategy.class.getName());

    /**
     * V3 广度门禁 — 当日标准形态(R2/R4/R8 触发且无否决)候选数下限。
     * 低于此数以"市场未给确定性格局"为由全日空仓(仅影响新开仓, 持仓照常出场)。
     * 设计依据: 单票形态是噪音, 全市场广度才是确定性 — 2023-2024 广度~2(年年小亏),
     * 2025 广度充足(主升年)。扫 4/6/8 三档定位甜点。
     */
    private static final int MIN_TRIGGERED_CANDIDATES = 5;

    /**
     * 入场时机评分（ETS）权重 — 排名分与框架置信度的混合比例。
     * 标定旋钮：{@code -Daigu.ets.rankWeight=0.4}、{@code -Daigu.ets.confidenceWeight=0.6}；
     * 不做归一化（默认相加为 1），改动后无需重启即可生效（每次评估现读）。
     */
    static final String ETS_RANK_WEIGHT_KEY = "aigu.ets.rankWeight";
    static final String ETS_CONFIDENCE_WEIGHT_KEY = "aigu.ets.confidenceWeight";
    static final double ETS_RANK_WEIGHT_DEFAULT = 0.4;
    static final double ETS_CONFIDENCE_WEIGHT_DEFAULT = 0.6;

    private final AiguTradeParams tp;
    private final TimingPolicy timing;
    private final KLineStore klineStore;
    private final List<ExitRule> exitRules;
    /** 艾古框架 — 全部规则/否决/过滤的唯一判定入口。 */
    private final AiguFramework aigu;

    /**
     * Phase 2 弱市档：regime ≤ {@link #phase2WeakRegimeMax} 时改用"上方抛压仅黄牌"框架，
     * 更高 regime 保持 calibrated，避免在高景气段压缩右尾仓位。
     * 默认关闭（{@code -Daigu.phase2.overheadCaution=true} 打开）。
     */
    static final String PHASE2_OVERHEAD_KEY = "aigu.phase2.overheadCaution";
    static final String PHASE2_WEAK_REGIME_KEY = "aigu.phase2.weakRegimeMax";
    /**
     * 择时评分弱档阈值：可交易日里 timingScore &lt; 该值时开抛压黄牌。
     * regime 实测只有 BULL/BEAR 两态（CHOP 仅数据不足时出现），单靠 regime 无法分层，
     * 所以弱市档以择时分作为真正判据。
     */
    static final String PHASE2_WEAK_TIMING_KEY = "aigu.phase2.weakTimingBelow";
    private final AiguFramework aiguWeak;
    private final int phase2WeakRegimeMax;
    private final double phase2WeakTimingBelow;

    /**
     * 弱择时首仓减半：决策日 {@code timingScore < 该值} 时首仓比例 ×0.5。
     * {@code <=0} 关闭（默认）；timing&lt;40 本来就被市况门控拦下，这里管 40–50 的弱档。
     */
    static final String WEAK_TIMING_HALF_KEY = "aigu.entry.weakTimingHalfBelow";
    private final double weakTimingHalfBelow;

    /**
     * Phase 4 弱市持仓风控：regime=0（基准跌破 200MA）时收紧移动止盈并提前离场。
     * 默认关闭（{@code -Daigu.regime0.risk=true} 打开）；参数：
     * {@code aigu.regime0.trailPct}(0.05) / {@code aigu.regime0.timeStopDays}(20) /
     * {@code aigu.regime0.profitFloor}(0.03)。
     */
    static final String REGIME0_RISK_KEY = "aigu.regime0.risk";
    static final String REGIME0_TRAIL_KEY = "aigu.regime0.trailPct";
    static final String REGIME0_TIMESTOP_KEY = "aigu.regime0.timeStopDays";
    static final String REGIME0_FLOOR_KEY = "aigu.regime0.profitFloor";
    private final boolean regime0Risk;
    private final double regime0TrailPct;
    private final int regime0TimeStopDays;
    private final double regime0ProfitFloor;
    /** 持仓峰值价 — 弱市移动止盈用（开启时才更新）。 */
    private final Map<String, Double> peakPx = new HashMap<>();

    /**
     * Risk-budget 组合风控（默认关闭）：按**组合净值回撤**给新开仓降档，
     * 只改仓位大小、不改入场/出场（与抛压黄牌/空头镜像不同，不砍右尾的机会）。
     * 旋钮：{@code aigu.riskbudget.enabled}、{@code warnDrawdown}(0.06)、
     * {@code severeDrawdown}(0.12)、{@code warnScale}(0.5)、{@code severeScale}(0.25)。
     */
    static final String RISK_BUDGET_KEY = "aigu.riskbudget.enabled";
    static final String RISK_BUDGET_WARN_DD_KEY = "aigu.riskbudget.warnDrawdown";
    static final String RISK_BUDGET_SEVERE_DD_KEY = "aigu.riskbudget.severeDrawdown";
    static final String RISK_BUDGET_WARN_SCALE_KEY = "aigu.riskbudget.warnScale";
    static final String RISK_BUDGET_SEVERE_SCALE_KEY = "aigu.riskbudget.severeScale";
    private final boolean riskBudget;
    private final double riskWarnDd;
    private final double riskSevereDd;
    private final double riskWarnScale;
    private final double riskSevereScale;
    /** 组合净值高水位 — 只在 riskBudget 开启时更新，用于计算回撤。 */
    private double peakNav;

    /** 策略定义 (评分入口 score + 规范 id)。 */
    private final ScoringProfile def = ScoringProfile.AIGU;

    /** K线实例级缓存 — 历史K线不可变, 一次拉取覆盖整个回测。 */
    private final Map<String, List<KLineBar>> barCache = new HashMap<>();

    /** 广度计数 — 已触发且未否决(含已持仓), 仅用于门禁, 与开仓资格解耦。 */
    private int triggeredCount(LocalDate date, List<StockScore> todayRanked, int scanTopN,
                               AiguFramework framework) {
        int scanned = 0, triggered = 0, triggeredButVetoed = 0;
        boolean diag = Boolean.getBoolean("aigu.diag");
        var hist = new java.util.TreeMap<String, Integer>();
        var trigHist = new java.util.TreeMap<String, Integer>();
        for (StockScore s : todayRanked) {
            if (scanned >= scanTopN) break;
            scanned++;
            List<KLineBar> bars = barsThrough(s.code(), date);
            if (bars == null || bars.size() < 80) continue;
            var a = framework.evaluate(bars);
            if (diag) {
                for (var t : a.triggers()) trigHist.merge(t.rule().name(), 1, Integer::sum);
            }
            if (a.triggered()) {
                triggered++;
            } else if (diag && a.context().valid()) {
                if (!a.triggers().isEmpty()) triggeredButVetoed++;
                for (var v : a.vetoes()) hist.merge(v.rule().name(), 1, Integer::sum);
                for (var v : a.shortSignals()) hist.merge(v.rule().name(), 1, Integer::sum);
                if (a.vetoes().isEmpty() && a.shortSignals().isEmpty()) {
                    hist.merge(a.watchers().isEmpty() ? "NO_SIGNAL" : "WATCH_ONLY", 1, Integer::sum);
                }
            }
        }
        if (diag) {
            LOG.info("广度诊断@" + date + " 扫描=" + scanned + " 触发=" + triggered
                + " 有信号被否=" + triggeredButVetoed + " 触发规则=" + trigHist
                + " 明细=" + hist);
        }
        return triggered;
    }

    /** 连亏熔断跟踪 — 持仓成本与最后可见价(组合级止损策略不可见, 只能靠持仓消失反推)。 */
    private final Map<String, Double> trackCost = new HashMap<>();
    private final Map<String, Double> trackLastPx = new HashMap<>();
    private int consecLosses;
    private LocalDate pauseUntil;

    /** 分段止盈已执行标记 — 每只每档只执行一次(+10%减1/3, +20%对剩余再减半)。 */
    private final Set<String> trimmed30 = new HashSet<>();
    private final Set<String> trimmed60 = new HashSet<>();

    public AiguStrategy(AiguTradeParams tp, TimingPolicy timing, KLineStore klineStore) {
        this.tp = tp;
        this.timing = timing;
        this.klineStore = klineStore;
        this.exitRules = List.of(
            new ExitRule.SignalReversal(30, StockScore::momentumScore));
        // 默认 calibrated = 与重构前逐笔等价；-Daigu.framework.mode=framework 启用
        // R1 修复、抛压/加速赶顶风险降档、空头镜像（实测未跑赢基线，见 docs/aigu-framework.md §9）。
        var baseConfig = AiguConfig.byMode(
            System.getProperty("aigu.framework.mode", "calibrated"));
        this.aigu = new AiguFramework(baseConfig);
        boolean phase2 = Boolean.parseBoolean(System.getProperty(PHASE2_OVERHEAD_KEY, "false"));
        this.phase2WeakRegimeMax = Integer.getInteger(PHASE2_WEAK_REGIME_KEY, 1);
        this.phase2WeakTimingBelow = CalibrationSettings.num(PHASE2_WEAK_TIMING_KEY, 50);
        this.weakTimingHalfBelow = CalibrationSettings.num(WEAK_TIMING_HALF_KEY, 0);
        this.regime0Risk = Boolean.parseBoolean(System.getProperty(REGIME0_RISK_KEY, "false"));
        this.regime0TrailPct = CalibrationSettings.num(REGIME0_TRAIL_KEY, 0.05);
        this.regime0TimeStopDays = CalibrationSettings.intNum(REGIME0_TIMESTOP_KEY, 20);
        this.regime0ProfitFloor = CalibrationSettings.num(REGIME0_FLOOR_KEY, 0.03);
        this.riskBudget = Boolean.parseBoolean(System.getProperty(RISK_BUDGET_KEY, "false"));
        this.riskWarnDd = CalibrationSettings.num(RISK_BUDGET_WARN_DD_KEY, 0.06);
        this.riskSevereDd = CalibrationSettings.num(RISK_BUDGET_SEVERE_DD_KEY, 0.12);
        this.riskWarnScale = CalibrationSettings.num(RISK_BUDGET_WARN_SCALE_KEY, 0.5);
        this.riskSevereScale = CalibrationSettings.num(RISK_BUDGET_SEVERE_SCALE_KEY, 0.25);
        this.aiguWeak = phase2
            ? new AiguFramework(AiguConfig.withOverheadCaution(baseConfig)) : null;
        LOG.info("AIGU 策略初始化: framework.mode="
            + System.getProperty("aigu.framework.mode", "calibrated")
            + ", ets.rankWeight=" + CalibrationSettings.num(ETS_RANK_WEIGHT_KEY, ETS_RANK_WEIGHT_DEFAULT)
            + ", ets.confidenceWeight=" + CalibrationSettings.num(
                ETS_CONFIDENCE_WEIGHT_KEY, ETS_CONFIDENCE_WEIGHT_DEFAULT)
            + ", phase2.overheadCaution=" + phase2
            + (phase2 ? " (regime≤" + phase2WeakRegimeMax
                + ", timing<" + phase2WeakTimingBelow + ")" : "")
            + ", weakTimingHalfBelow=" + weakTimingHalfBelow
            + ", regime0Risk=" + regime0Risk
            + (regime0Risk ? " (trail=" + regime0TrailPct + ", timeStop=" + regime0TimeStopDays
                + "d, floor=" + regime0ProfitFloor + ")" : "")
            + ", riskBudget=" + riskBudget
            + (riskBudget ? " (warn=" + riskWarnDd + "/" + riskWarnScale
                + ", severe=" + riskSevereDd + "/" + riskSevereScale + ")" : ""));
    }

    /** 弱择时首仓倍率：{@code halfBelow>0 && timing<halfBelow} → 0.5，否则 1.0。纯函数便于单测。 */
    static double weakTimingScale(double timingScore, double halfBelow) {
        return halfBelow > 0 && timingScore < halfBelow ? 0.5 : 1.0;
    }

    /**
     * Risk-budget 降档倍率：组合回撤越深，新开仓越小。
     * 纯函数便于单测；{@code warnDd/severeDd <= 0} 表示该档关闭。
     */
    static double riskBudgetScale(double drawdown, double warnDd, double severeDd,
                                  double warnScale, double severeScale) {
        return com.jujin.harness.strategy.policy.RiskBudget.scale(
            drawdown, warnDd, severeDd, warnScale, severeScale);
    }

    /** 弱市移动止盈：盈利中且从峰值回撤 ≥ trailPct 时离场。纯函数便于单测。 */
    static boolean regime0TrailHit(double returnPct, double peak, double px, double trailPct) {
        return returnPct > 0 && peak > 0 && trailPct > 0 && px <= peak * (1 - trailPct);
    }

    /** 入场时机评分 = 排名分×w1 + 框架置信度×w2（纯函数，便于单测与标定回放）。 */
    static double composeEts(double baseScore, double confidence,
                             double rankWeight, double confidenceWeight) {
        return baseScore * rankWeight + confidence * confidenceWeight;
    }

    @Override public String strategyId() { return def.id(); }

    @Override public double score(StockFactors factors) { return def.score(factors); }

    /** 艾古: 行业内标准化不适用 — 量价形态跨行业同构。 */
    @Override public boolean applyIndustryNormalization() { return false; }

    /** 艾古: 排除北交所。 */
    @Override public boolean excludeBse() { return true; }

    /** 质量门禁: 仅排除巨亏/高杠杆垃圾股(公理四"机构=散户", 弱基本面过滤)。 */
    @Override public boolean gatesPass(List<String> fundLines) {
        return GateRules.momentumQualityPass(fundLines);
    }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();

        // Risk-budget：每个决策日更新组合净值高水位（仅新开仓降档时用）
        double navNow = nav(holdings, availableCash);
        if (riskBudget) peakNav = Math.max(peakNav, navNow);
        double portfolioDrawdown = riskBudget && peakNav > 0
            ? Math.max(0, 1 - navNow / peakNav) : 0;

        // Phase 2 弱市档：regime ≤ weakMax 或择时 < weakTimingBelow 时改用
        // "上方抛压仅黄牌"框架；高景气段保持 calibrated，避免压缩右尾仓位。
        boolean weakDay = aiguWeak != null
            && (snapshot.trendRegime() <= phase2WeakRegimeMax
                || snapshot.timingScore() < phase2WeakTimingBelow);
        AiguFramework fw = weakDay ? aiguWeak : aigu;
        if (weakDay) {
            LOG.info("Phase2 弱市档@" + date + " regime=" + snapshot.trendRegime()
                + " timing=" + Math.round(snapshot.timingScore()));
        }

        // 持仓编码集(供换股审视使用) — 在出场循环前声明
        var heldCodes = holdingCodes(holdings);
        if (regime0Risk) {
            // 已离场的编码清掉峰值，重进时从新成本重新跟踪
            peakPx.keySet().retainAll(heldCodes);
        }

        // ══ 出场: 硬止损/移动止盈交给组合级金字塔; 此处管信号反转+时间止损+加速赶顶 ══
        for (Position pos : holdings) {
            var score = findScore(pos.code(), todayRanked);
            boolean ruleExited = false;
            for (var rule : exitRules) {
                var exit = rule.check(pos, score, snapshot, date);
                var e = exit.orElse(null); if (e != null) { orders.add(e); ruleExited = true; break; }
            }
            if (ruleExited) continue;

            // Phase 4 弱市持仓风控：regime=0 时收紧移动止盈 + 提前离场（默认关闭）
            if (regime0Risk) {
                double px = pos.currentPrice();
                if (px <= 0) {
                    try { px = snapshot.price(pos.code()); } catch (Exception ignored) { px = 0; }
                }
                if (px > 0) {
                    double peak = Math.max(peakPx.getOrDefault(pos.code(), pos.avgCost()), px);
                    peakPx.put(pos.code(), peak);
                    if (snapshot.trendRegime() == 0) {
                        double ret = pos.returnPct();
                        if (regime0TrailHit(ret, peak, px, regime0TrailPct)) {
                            orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                                "弱市移动止盈 峰值回撤"
                                    + Math.round((1 - px / peak) * 1000) / 10.0 + "%"));
                            continue;
                        }
                        if (pos.holdingDays(date) > regime0TimeStopDays
                                && ret < regime0ProfitFloor) {
                            orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                                "弱市提前离场 " + pos.holdingDays(date) + "天 收益"
                                    + Math.round(ret * 1000) / 10.0 + "%"));
                            continue;
                        }
                    }
                }
            }

            // 艾古否决出场（仅 framework 模式）：持仓股命中一票否决/空头镜像 → 当日退出。
            // 旧实现只检查动量分崩塌，文档写了"持仓命中否决必须当日退出"但代码没做。
            if (aigu.config().filters().exitOnVeto() || aigu.config().filters().exitOnShort()) {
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
            // 时间止损: 持有超过 maxHolding 且未获利 → 形态失败, 认输
            if (pos.holdingDays(date) > tp.maxHoldingCalendarDays() && pos.returnPct() < 0.03) {
                orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                    "时间止损 " + pos.holdingDays(date) + "天 收益"
                        + Math.round(pos.returnPct() * 1000) / 10.0 + "%"));
                continue;
            }
            // 分段止盈: 赢家分批锁定, 从根上消灭"赢转亏"(回测 688729/688039 都是 +25% 拿成亏损)
            // +10%减1/3, +20%对剩余再减半(累计减掉 2/3, 留 1/3 随移动止盈跑)。
            //
            // 档位扫描定稿(2026-10-11 单变量, 其余保持原配置), 4年期 2022-10~2026-09:
            //   无止盈 +11.19% < +50/100 +15.35% < +30/60 +19.27%(旧定稿)
            //   < +20/40 +26.11% < 【+10/20 +40.67%】< +5/10 +19.37%(过紧回落)
            // 21个月同窗: +40.77%(旧) → +61.51%(新), Sharpe 1.14→1.50, 回撤 15.01%→12.91%
            // 结论: 本策略边际是短暴拉均值回归, 止盈存在内部最优(10/20) —
            // 太松让利润跑掉, 太紧砍掉会跑的仓位; 扫描曲线为凹, 顶点即定稿值。
            double ret = pos.returnPct();
            if (ret >= 0.20 && trimmed60.add(pos.code())) {
                orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                    "分段止盈 +20%减半(累计锁定2/3)"));
            } else if (ret >= 0.10 && trimmed30.add(pos.code())) {
                orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 1.0 / 3,
                    "分段止盈 +10%减1/3锁定"));
            }
        }

        var exited = exitedCodes(orders);

        // 连亏跟踪 + 熔断: 连续 3 笔亏损离场 → 暂停开仓 7 自然日(约 5 交易日), 只出不进
        updateLossTracking(holdings, snapshot, date);
        if (pauseUntil != null && !date.isAfter(pauseUntil)) return orders;

        // ══ 入场: 扫描候选, 按入场时机评分排序 ══
        // 市况门控(公理五): 弱市不接形态突破 — 看得见的机会就是风险。
        // V3 广度门禁(2026-10-15): 日线 regime 过滤(V1 timingScore50/V2 regime==2)
        // 对弱市年无效 — benchmark 局部趋势在 2023-2024 也常给强势信号, 残仓照亏。
        // 改为数"当日全市场标准形态触发数": 广度不足即以无确定性格局为由空仓。
        // 实测语境: 2025 主升年日均触发充足(部署 5.76/8 仓), 2023-2024 广度 ~2 —
        // 广度为王, "整个市场都不给标准结构"正是艾古"宁可放空"的现代表述。
        // V6(2026-10-16): 200MA 真牛门禁 — 价>MA200 但 MA200 仍下行 = 熊市反弹(假牛), 不接。
        // 离线实测(SH000905): 2022 上半年 MA200 单边下行被拦(2022Q4 -4.95%→0%), 2025 全程上行放行。
        // V8b(2026-10-17): 广度门禁先行且含已持仓编码 — "当日全市场标准形态触发数"。
        // (实测与 V6 逐日等价 — 已持仓消化候选并非真问题, 保留为门禁语义明确化。)
        // 已测废案(V1-V10, 详见 docs/aigu-pattern-standard.md §8): timingScore50、regime==2、
        // 广度4/6、月K三态兜底(误杀2025中途回撤-28pp)、MA200斜率阈值/修复豁免(2023坏日与
        // 好日在市场级变量上同值)、广度爆发豁免(实测 +47.30%→+8.01%: 深熊单日广度爆发与
        // 924 政策REV在快变量层同样不可分, 2022-11/2023 六次/2024 三次误开仓将 2025 拖到 +19.5%)。
        // 2023 残差 -3.24% 为已知边界, 空仓不亏原则下接受。
        // 门禁诊断日志: 每调仓日一行, 记录被哪层拦/触发广度, 无行为影响(已回归验证。
        // 供"为何未买"归因与未来标定, 勿删)。
        int triggeredBreadth = triggeredCount(date, todayRanked, tp.scanTopN(), fw);
        if (snapshot.trendRegime() < 1 || snapshot.timingScore() < 40
                || !snapshot.fallback().benchmarkMa200Rising(date)) {
            LOG.info("门禁诊断@" + date + " 市况拦: regime=" + snapshot.trendRegime()
                + " timing=" + Math.round(snapshot.timingScore())
                + " ma200Rising=" + snapshot.fallback().benchmarkMa200Rising(date)
                + " 触发广度=" + triggeredBreadth + "/" + MIN_TRIGGERED_CANDIDATES);
            return orders;
        }
        if (triggeredBreadth < MIN_TRIGGERED_CANDIDATES) {
            LOG.info("门禁诊断@" + date + " 广度拦: regime=2 timing≥40 ma200Rising=true"
                + " 触发广度=" + triggeredBreadth + "/" + MIN_TRIGGERED_CANDIDATES);
            return orders;
        }
        int targetCount = Math.min(tp.holdCount(),
            Math.max(timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d()), 3));
        int slots = targetCount - (int) holdings.stream()
            .filter(p -> !exited.contains(p.code())).count();
        if (slots <= 0) return orders;

        // 收集所有可开仓候选（不再计入已持仓编码的假广度），按入场时机评分排序
        var candidates = new ArrayList<CandidateEntry>();
        var vetoHist = new java.util.TreeMap<String, Integer>();
        boolean diag = Boolean.getBoolean("aigu.diag");
        // 标定旋钮每次评估现读（ParameterCalibrationService 运行期可改）
        double etsRankWeight = CalibrationSettings.num(ETS_RANK_WEIGHT_KEY, ETS_RANK_WEIGHT_DEFAULT);
        double etsConfidenceWeight = CalibrationSettings.num(
            ETS_CONFIDENCE_WEIGHT_KEY, ETS_CONFIDENCE_WEIGHT_DEFAULT);
        int scanned = 0, triggered = 0;
        for (StockScore s : todayRanked) {
            if (scanned >= tp.scanTopN()) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            scanned++;

            List<KLineBar> bars = barsThrough(s.code(), date);
            if (bars == null || bars.size() < 80) continue;

            AiguAssessment assessment = fw.evaluate(bars);
            if (weakDay && assessment.triggered() && !assessment.cautions().isEmpty()) {
                LOG.info("Phase2 黄牌@" + date + " " + s.code() + " "
                    + assessment.cautions().stream()
                        .map(c -> c.rule().name() + "/" + Math.round(c.confidence()))
                        .toList());
            }
            if (!assessment.triggered()) {
                if (diag && assessment.context().valid()) {
                    for (var v : assessment.vetoes()) {
                        vetoHist.merge(v.rule().name(), 1, Integer::sum);
                    }
                    for (var v : assessment.shortSignals()) {
                        vetoHist.merge(v.rule().name(), 1, Integer::sum);
                    }
                    if (assessment.vetoes().isEmpty() && assessment.shortSignals().isEmpty()) {
                        vetoHist.merge("NO_SIGNAL", 1, Integer::sum);
                    }
                }
                continue;
            }
            triggered++;

            double price = snapshot.price(s.code());
            if (price <= 0) continue;

            // 入场时机评分: 预排名分 × w1 + 框架置信度 × w2（默认 0.4 / 0.6，可标定）
            double baseScore = s.compositeFor(def.id());
            double signalConf = assessment.entryTimingScore();
            double entryTimingScore = composeEts(baseScore, signalConf,
                etsRankWeight, etsConfidenceWeight);

            candidates.add(new CandidateEntry(s, assessment, price, entryTimingScore));
        }

        if (diag && candidates.isEmpty() && slots > 0) {
            LOG.info("候选诊断@" + date + " 扫描=" + scanned + " 触发=" + triggered
                + " 否决=" + vetoHist);
        }

        // 按入场时机评分降序排序，选择最佳入场
        candidates.sort((a, b) -> Double.compare(b.entryTimingScore, a.entryTimingScore));

        double nav = navNow;
        for (var cand : candidates) {
            if (slots <= 0) break;
            // 分级仓位: 高置信给足, 低置信降档; 20cm 股(创业/科创)首仓减半(波动大、止损宽)
            double entryPct = tp.firstEntryPct();
            if (BacktestPortfolio.isWideSwingCode(cand.score().code())) entryPct *= 0.5;
            // 仓位档与框架 positionScale 同源（EntrySizing）：60/45 阈值只在那一处定义
            entryPct *= EntrySizing.scaleFor(cand.entryTimingScore());
            // 弱择时档（Phase 3 实验）：40–50 的决策日首仓减半；timing<40 已被市况门控拦下
            double weakScale = weakTimingScale(snapshot.timingScore(), weakTimingHalfBelow);
            if (weakScale < 1.0) {
                entryPct *= weakScale;
                LOG.info("AIGU 弱择时减半@" + date + " " + cand.score().code()
                    + " timing=" + Math.round(snapshot.timingScore()));
            }
            // Risk-budget：组合回撤档位只缩小新仓，不阻止入场
            double riskScale = riskBudget
                ? riskBudgetScale(portfolioDrawdown, riskWarnDd, riskSevereDd,
                    riskWarnScale, riskSevereScale)
                : 1.0;
            if (riskScale < 1.0) {
                entryPct *= riskScale;
                LOG.info("AIGU 风险预算降档@" + date + " " + cand.score().code()
                    + " 组合回撤=" + Math.round(portfolioDrawdown * 1000) / 10.0
                    + "% ×" + riskScale);
            }
            int lots = (int) Math.max(1, Math.floor(
                nav * entryPct / cand.price() / 100));
            orders.add(new Order.Enter(cand.score().code(), cand.score().name(), lots * 100 * cand.price(), cand.price,
                "AIGU " + cand.assessment().describe() + " 评分=" + Math.round(cand.entryTimingScore),
                (int) cand.entryTimingScore, lots));
            heldCodes.add(cand.score().code());
            slots--;
        }
        return orders;
    }

    /** 候选入场记录。 */
    private record CandidateEntry(
        StockScore score,
        AiguAssessment assessment,
        double price,
        double entryTimingScore
    ) {}

    /**
     * 连亏跟踪 — 组合级止损/止盈在策略视野之外执行, 只能靠"持仓消失"反推。
     * 跟踪中消失且估算为亏损 → 连亏计数+1(满 3 触发 7 天暂停); 盈利消失 → 清零。
     * 价格未知(数据缺口)不计数, 避免误触发。
     */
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
            try { px = snapshot.price(code); } catch (Exception ignored) { /* 缺口 */ }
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
                        pauseUntil = date.plusDays(7); // 约 5 个交易日
                        consecLosses = 0;
                    }
                } else {
                    consecLosses = 0;
                }
            }
        }
    }

    /** 截取 date 当日为止的日K(实例缓存, 历史不可变)。 */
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
        // 切片到 date 当日(防前视)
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
        var s = new HashSet<String>(); holdings.forEach(p -> s.add(p.code())); return s;
    }

    private static Set<String> exitedCodes(List<Order> orders) {
        var s = new HashSet<String>();
        for (Order o : orders) if (o instanceof Order.Exit x) s.add(x.code());
        return s;
    }
}
