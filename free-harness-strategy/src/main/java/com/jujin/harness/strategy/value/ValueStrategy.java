package com.jujin.harness.strategy.value;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.indicator.AiguSignalDetector;
import com.jujin.harness.market.service.SectorRSService;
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
 * 价值型策略 V2 — 逆向 + 价值 + 月K大趋势状态机：等价值回归，底部区域左/右侧建仓，可空仓。
 *
 * <p><b>逆向</b>：不入场即不追高，入场估值门槛 55 分（便宜才买），
 * 首仓 = 单票上限 × 首仓比例 × 状态机乘数（默认 20%×100%，FULL 20% / WAIT 16% / PROBE 20%）。
 *
 * <p><b>月K大趋势状态机</b>（{@link MarketSnapshot#benchmarkMonthlyPhase}）：
 * <ul>
 *   <li>{@code WAIT} 空仓态（月K在5月均线下且均线下行）→ 只观察等拐头，目标持仓 ≤ {@code waitMaxHold}（2 只），
 *       首仓 {@code waitEntrySize}×（0.8×，约 16% 净值试探）</li>
 *   <li>{@code PROBE} 试探态（均线走平/拐头）→ 底部区域试探建仓，目标持仓 ≤ {@code probeMaxHold}（3 只），
 *       首仓 {@code probeEntrySize}×（1.0×，约 20%）</li>
 *   <li>{@code FULL} 确认态（站上5月均线且均线上行）→ 正常建仓/补仓</li>
 * </ul>
 *
 * <p><b>建仓过程</b>（先底仓试探, 再阶梯摊薄, 右侧确认加仓）：
 * <ol>
 *   <li><b>底仓</b>：试探仓, 建仓后 {@code ladderObserveDays} 个交易日的观察期</li>
 *   <li><b>左侧阶梯</b>：观察期后每再跌 {@code ladderDrop} 补一档, 最多 {@code ladderSteps} 档,
 *       补仓量逐档递增 {@code ladderRatio}+{@code ladderRatioStep}×(档-1),
 *       档间至少间隔 {@code ladderMinGapDays} 交易日; 前提门: valueScore ≥ 55 且 fundamentalScore ≥ 55</li>
 *   <li><b>右侧 aigu 确认</b>：持仓期最低价反弹 ≥10% 且 {@code roadmapStage} ≥ 60（洗盘/主升, 吸筹转强）
 *       且价值分 ≥65 — 双确认, 加仓量 = 单票上限 × {@code rightAddRatio}(2% 净值)</li>
 * </ol>
 *
 * <p><b>重评调仓</b>：每 {@code reviewTradingDays} 个交易日重评持仓, 评分滑落需连续两次确认
 * （valueScore &lt; {@code reviewDropScore} 或 排名跌出前 {@code reviewRankCut}）
 * 才卖出让位, 单次最多 {@code reviewMaxSells} 只 — 降低评分噪音造成的换股。
 *
 * <p>出场与仓位管理：
 * <ul>
 *   <li>个股整体收益达到 {@code takeProfit} 时减半落袋，保留剩余仓位吃后续涨幅</li>
 *   <li>峰值回撤15%/20%由评分门控减仓，峰值回撤35%为组合级兜底</li>
 *   <li>信号破位 / 估值过高 / 基本面恶化 / 价值陷阱 → 退出</li>
 * </ul>
 */
public final class ValueStrategy implements TradingStrategy {

    private final ValueTradeParams tp;
    private final TimingPolicy timing;
    private final SectorRSService sectorRSService;
    private final boolean monitoringEnabled;
    private final List<ExitRule> exitRules;
    private static final double OVERVALUATION_EXIT = 25;
    /** 入场"不贵"门槛 — 旧实现写死 OVERVALUATION_EXIT+30=55; 门禁复核(2026-11-01)
     *  下调为 45（与 valueScore 门 45 同步），可经 -Dvalue.valuationMin 覆盖。 */
    private final double VALUATION_ENTRY_MIN = Double.parseDouble(
        com.jujin.harness.market.CalibrationSettings.str("value.valuationMin", "45"));

    /**
     * 入场价值分的**截面分位门**（门禁复核 2026-11-01）。
     *
     * <p>绝对分阈值(55)在因子标度变化/分数压缩的年份会把策略饿成空仓：实测 2026-10-30
     * 全市场 valueScore 最高只有 58.2、≥55 的仅 7 只(5533 中 0.13%)，策略 22 个月只成交 43 笔、
     * 平均部署 20%。改为"当日截面前 p 分位"后，选股面随市况自适应，年份无关。
     * {@code value.entryPct} 默认 0 = 关闭(保持旧绝对门)，标定用 0.98(=前2%)。
     */
    private final double ENTRY_PCT = Double.parseDouble(
        com.jujin.harness.market.CalibrationSettings.str("value.entryPct", "0"));
    /** 分位门的地板分 — 防止"矮子里拔将军"把明显不好的票买进来。 */
    private final double ENTRY_PCT_FLOOR = Double.parseDouble(
        com.jujin.harness.market.CalibrationSettings.str("value.entryPctFloor", "45"));

    /** 右侧翻转确认: 从持仓期最低价反弹该比例视为趋势翻转。 */
    private static final double REVERSAL_BOUNCE = 0.10;

    /** 持仓期最低价跟踪（翻转确认用，随每日价格更新）。 */
    private final Map<String, Double> lowSinceEntry = new HashMap<>();
    /** 已持有交易日计数（阶梯观察期/档间隔用, 随每日评估递增）。 */
    private final Map<String, Integer> heldTradingDays = new HashMap<>();
    /** 距上次补仓交易日计数（档间隔用, 补仓后归零）。 */
    private final Map<String, Integer> daysSinceLadder = new HashMap<>();
    /** 阶梯补仓已补到的档位（码 → 档号 1..ladderSteps）。 */
    private final Map<String, Integer> ladderStepTaken = new HashMap<>();
    /** 垒砖模型状态: 最近一砖的价格 / 已建砖数 / 距上一砖的交易日 / 逆击加速冷却。 */
    private final Map<String, Double> lastBrickPrice = new HashMap<>();
    private final Map<String, Integer> bricks = new HashMap<>();
    private final Map<String, Integer> daysSinceBrick = new HashMap<>();
    private final Map<String, Integer> strikeCooldown = new HashMap<>();
    /** K 线入口（仅垒砖模型的逆击判定用；构造可空）。 */
    private final KLineStore klineStore;

    /** 距上次重评的交易日计数（evaluate 按交易日调用）。 */
    private int tradingDaysSinceReview = 0;
    /** 重评弱势确认次数 — 单次评分/排名波动不立即换股。 */
    private final Map<String, Integer> reviewWeakCounts = new HashMap<>();
    private static final int REVIEW_CONFIRMATIONS = 2;

    /** 策略定义 (评分入口 score + 规范 id)。 */
    private final ScoringProfile def = ScoringProfile.VALUE;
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
    /** 重进最小差价: 现价 ≤ 卖出价 × (1−0.10)。8折过严导致重评卖出的优质股永远无法接回。 */
    private static final double REENTRY_DISCOUNT = 0.90;

    /** 峰值深回撤重建: 清仓后从持仓峰值下跌 ≥30% 视为超跌错杀，重新建仓。 */
    private static final double PEAK_CRASH_RATIO = 0.70;

    /** 重评确认2: 排名跌出前N但价值分仍 ≥60 → 视为板块轮动噪音, 不卖 (健康赢家不因轮动让位)。 */
    private static final double REVIEW_RANK_SCORE = 60.0;

    /** 评分双确认: 峰值回撤20%时, valueScore ≥ 此值视为错杀(减半不清仓)。 */
    private static final double PULLBACK_MISTAKE_SCORE = 50.0;

    /** 回撤15%评分门控: valueScore ≥ 此值视为洗盘(不减半, 满仓吃涨幅)。
     * 实测 55-59 区间减半后多数V型反弹(招商轮船/国泰海通), 与错杀线50对齐仅留窄缓冲。 */
    private static final double WASHOUT_SCORE = 52.0;

    /** 价值陷阱确认期(自然日): 亏损>25% 且持有超过此天数 → 认输换仓。 */
    private static final int VALUE_TRAP_CALENDAR_DAYS = 120;

    // ═══════════════════════════════════════════════════════════════
    // 垒砖模型（-Dvalue.model=brick）— 逆向价值的核心理念
    //
    //   找低估 → 小砖首建（3% 净值，而非一次 20%）→ 每跌 6% 补一砖 →
    //   最多 8 砖（≈24%，受单票上限约束）→ 耐心等价值回归。
    //   aigu 逆击（R2 有效逆击 / R4 双底突破）出现且仍低估时，该砖加倍并即时触发，
    //   目的是提高资金使用率（钱不闲着），不是改变"低位累计、摊低成本"的骨架。
    //
    //   默认关闭（保留原状态机模型），标定用 -Dvalue.model=brick 打开。
    // ═══════════════════════════════════════════════════════════════
    private final boolean BRICK_MODEL =
        !"off".equalsIgnoreCase(com.jujin.harness.market.CalibrationSettings.str("value.model", "brick"));
    private final double BRICK_PCT =
        com.jujin.harness.market.CalibrationSettings.num("value.brickPct", 0.03);      // 单砖 = 净值 3%
    private final double BRICK_DROP =
        com.jujin.harness.market.CalibrationSettings.num("value.brickDrop", 0.06);      // 每跌 6% 补一砖
    private final int BRICK_MAX =
        Integer.getInteger("value.brickMax", 8);                                // 最多 8 砖
    private final int BRICK_GAP_DAYS =
        Integer.getInteger("value.brickGap", 2);                                // 砖间隔（交易日）
    private final double BRICK_SCORE_MIN =
        com.jujin.harness.market.CalibrationSettings.num("value.brickScore", 45);       // 补砖时价值分下限
    private final double BRICK_FUND_MIN =
        com.jujin.harness.market.CalibrationSettings.num("value.brickFund", 40);        // 补砖时基本面分下限
    private final double BRICK_VAL_MIN =
        com.jujin.harness.market.CalibrationSettings.num("value.brickVal", 45);         // 补砖时"仍不贵"下限
    private final double BRICK_STRIKE_MUL =
        com.jujin.harness.market.CalibrationSettings.num("value.brickStrikeMul", 2.0);  // 逆击砖倍数
    private final int BRICK_STRIKE_COOLDOWN =
        Integer.getInteger("value.brickStrikeCooldown", 5);                     // 逆击加速冷却（交易日）
    private final int BRICK_HOLD =
        Integer.getInteger("value.brickHold", 8);                               // 垒砖模型持仓上限

    // ── 组合级回撤闸门（2026-11-01）────────────────────────────────
    // 逆向价值没有个股硬止损，熊市年靠"越跌越买"会把回撤放大（2022 实测 47%）。
    // 闸门不是止损个股，而是组合层面的风险预算：净值从峰值回撤到阈值时降半仓并停手，
    // 等回撤修复到 recovery 才重新允许建仓（滞回，避免阈值附近来回交易）。
    private final double DD_GUARD =
        com.jujin.harness.market.CalibrationSettings.num("value.ddGuard", 0.20);
    private final double DD_GUARD_DEEP =
        com.jujin.harness.market.CalibrationSettings.num("value.ddGuard2", 0.30);
    private final double DD_RECOVER =
        com.jujin.harness.market.CalibrationSettings.num("value.ddRecover", 0.10);

    /**
     * 组合净值**滚动**峰值（120 交易日窗口）/ 是否处于防守态 / 已降仓档位。
     *
     * <p>为什么用滚动峰值而不是历史最高：曾用全历史峰值 → 一旦净值创新高后回撤 20%，
     * 闸门降仓并停手；由于不再有新增收益，净值再也回不到"全历史峰值 -10%"，闸门永久锁死
     * （2022 实测：1 月抗原行情 +25% 后全年空仓）。滚动窗口让闸门随市场记忆一起老化。
     */
    private final java.util.ArrayDeque<double[]> navHistory = new java.util.ArrayDeque<>();
    private static final int NAV_PEAK_WINDOW = 120;
    private double peakNav = 0;
    private boolean defenseOn = false;
    private int ddStage = 0;

    public ValueStrategy(ValueParams params, SectorRSService sectorRSService, KLineStore klineStore) {
        this.tp = params.trade();
        this.timing = params.timing();
        this.sectorRSService = sectorRSService;
        this.klineStore = klineStore;
        this.monitoringEnabled = sectorRSService != null;
        var rules = new ArrayList<ExitRule>();
        rules.add(new ExitRule.SignalReversal(tp.scoreFloor(), StockScore::valueScore));
        this.exitRules = List.copyOf(rules);
    }

    /** 兼容旧构造（无 K 线入口 → 垒砖模型的逆击加速不可用，其余照常）。 */
    public ValueStrategy(ValueParams params, SectorRSService sectorRSService) {
        this(params, sectorRSService, null);
    }

    public ValueStrategy(ValueParams params) {
        this(params, null, null);
    }

    public ValueStrategy() {
        this(ValueParams.defaults(), null, null);
    }

    @Override public String strategyId() { return def.id(); }

    @Override public double score(StockFactors factors) { return def.score(factors); }

    /** 价值逆向: 减半后不逆击回补, 避免高频买回。 */
    @Override public boolean counterStrikeBuyBack() { return false; }

    /** 价值池排除北交所。 */
    @Override public boolean excludeBse() { return true; }

    /** 价值型: 行业内 PE/PB 标准化。 */
    @Override public boolean applyIndustryNormalization() { return true; }

    /** 基本面低频: 20 交易日刷新评分。
     * 实测 10 天会撞上稀疏数据期生成的劣质缓存网格; 20 天与既有健康缓存对齐。 */
    @Override public int scoreRefreshInterval() { return 20; }

    /** 价值兼容旧版分数缓存 (v2/无版本号) 以便复用已验证分数。 */
    /** 价值门禁: 质量(盈利真实性)。规模门控已移除 — 0820 重构误将其接入评分管线,
     * 候选池从 ~1000 只缩到 ~150 只(年营收≥100亿), 与全部已验证回测的宽池口径断裂;
     * 规模控制由流动性过滤 + 入场评分门槛承担。 */
    @Override public boolean gatesPass(List<String> fundLines) {
        return GateRules.valueQualityPass(fundLines);
    }

    @Override public java.util.function.Predicate<com.jujin.harness.strategy.FactorPanel.Row>
            panelGate() { return row -> row.valueGatePass(); }

    /** 资产类别门禁：只有"便宜 + 有分红 + 不是高估值故事 + 盈利质量达标"的标的进池。 */
    @Override public boolean factorsPass(StockFactors factors) {
        return GateRules.valueClassPass(factors);
    }

    @Override public java.util.function.Function<StockFactors, GateRules.ValueClassReject>
            valueClassRejectReason() { return GateRules::valueClassRejectReason; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);
        // 清理已退出持仓的跟踪状态（持仓期低点/加仓标记/减半标记/阶梯/观察期）
        lowSinceEntry.keySet().removeIf(c -> !heldCodes.contains(c));
        heldTradingDays.keySet().removeIf(c -> !heldCodes.contains(c));
        daysSinceLadder.keySet().removeIf(c -> !heldCodes.contains(c));
        ladderStepTaken.keySet().removeIf(c -> !heldCodes.contains(c));
        addedRight.removeIf(c -> !heldCodes.contains(c));
        halved.removeIf(c -> !heldCodes.contains(c));
        halvedTwice.removeIf(c -> !heldCodes.contains(c));
        halved15.removeIf(c -> !heldCodes.contains(c));
        halvedOval.removeIf(c -> !heldCodes.contains(c));
        reviewWeakCounts.keySet().removeIf(c -> !heldCodes.contains(c));
        lastBrickPrice.keySet().removeIf(c -> !heldCodes.contains(c));
        bricks.keySet().removeIf(c -> !heldCodes.contains(c));
        daysSinceBrick.keySet().removeIf(c -> !heldCodes.contains(c));
        strikeCooldown.keySet().removeIf(c -> !heldCodes.contains(c));
        int targetCount = timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d());

        if (targetCount == 0) {
            for (Position pos : holdings)
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    String.format("择时空仓 评分%.0f", snapshot.timingScore())));
        } else {
            // 已持有交易日 + 距上次补仓日 逐日递增（本次评估 = 一个交易日）
            for (Position pos : holdings) {
                heldTradingDays.merge(pos.code(), 1, Integer::sum);
                daysSinceLadder.merge(pos.code(), 1, Integer::sum);
                daysSinceBrick.merge(pos.code(), 1, Integer::sum);
                strikeCooldown.computeIfPresent(pos.code(), (k, v) -> Math.max(0, v - 1));
            }
            // 组合回撤闸门：净值回撤超阈值 → 降半仓 + 停开新仓（滞回恢复）
            double navNow = nav(holdings, availableCash);
            navHistory.addLast(new double[]{navNow});
            while (navHistory.size() > NAV_PEAK_WINDOW) navHistory.removeFirst();
            double windowPeak = 0;
            for (double[] v : navHistory) windowPeak = Math.max(windowPeak, v[0]);
            peakNav = windowPeak;
            double ddNow = peakNav > 0 ? navNow / peakNav - 1 : 0;
            if (ddNow <= -DD_GUARD) defenseOn = true;
            else if (ddNow >= -DD_RECOVER) defenseOn = false;
            if (defenseOn && !holdings.isEmpty()) {
                int stage = ddNow <= -DD_GUARD_DEEP ? 2 : 1;
                if (stage > ddStage) {
                    String why = String.format("组合回撤闸门 净值回撤%.0f%% (-%.0f%%档) 减半",
                        ddNow * 100, stage == 2 ? DD_GUARD_DEEP * 100 : DD_GUARD * 100);
                    for (Position pos : holdings) {
                        orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5, why));
                    }
                    ddStage = stage;
                }
            } else if (ddStage > 0 && !defenseOn) {
                ddStage = 0;   // 已修复：允许后续再次触发
            }

            // 2周重评日判定
            tradingDaysSinceReview++;
            boolean reviewDay = tradingDaysSinceReview >= tp.reviewTradingDays();
            if (reviewDay) tradingDaysSinceReview = 0;
            int reviewSells = 0;

            // 出场：ExitRule 列表 + 价值特有逻辑
            for (Position pos : holdings) {
                var score = findScore(pos.code(), todayRanked);

                // 2周重评调仓: 评分滑落（分数跌破或排名跌出前N）→ 卖出让位, 释放资金换新标的
                if (reviewDay && score.isPresent()) {
                    int rank = todayRanked.indexOf(score.get());
                    double vs = score.get().valueScore();
                    // 评分滑落 → 卖; 仅排名滑落 → 需价值分同时走平庸(<60)才确认,
                    // 评分健康的高分股不因板块轮动让位 (海油式误卖)
                    boolean weak = vs < tp.reviewDropScore()
                        || (rank > tp.reviewRankCut() && vs < REVIEW_RANK_SCORE);
                    boolean confirmedWeak = false;
                    if (weak) {
                        int confirmations = reviewWeakCounts.merge(pos.code(), 1, Integer::sum);
                        confirmedWeak = confirmations >= REVIEW_CONFIRMATIONS;
                    } else {
                        reviewWeakCounts.remove(pos.code());
                    }
                    if (confirmedWeak && reviewSells < tp.reviewMaxSells()) {
                        orders.add(new Order.Exit(pos.code(), ExitReason.RANK_DECLINE,
                            String.format("2周重评 价值%.0f 排名%d 滑落",
                                score.get().valueScore(), rank + 1)));
                        reviewWeakCounts.remove(pos.code());
                        reviewSells++;
                        continue;
                    }
                }

                // 记录卖出价/持仓峰值 — 供"低吸差价重进"判定
                double px = snapshot.price(pos.code());
                if (px > 0) {
                    exitPrice.put(pos.code(), px);
                    if (pos.peakPrice() > 0) exitPeak.put(pos.code(), pos.peakPrice());
                }

                // 个股整体收益(相对成本) ≥50% → 减半落袋（锁定利润一次，剩余持有吃后续涨幅）
                if (!halved.contains(pos.code())
                        && tp.takeProfit() > 0 && pos.returnPct() >= tp.takeProfit()) {
                    orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                        String.format("收益%.0f%%减半", pos.returnPct() * 100)));
                    halved.add(pos.code());
                    continue;
                }

                // 峰值回撤 15% 评分门控 (组合级 15% 减半已移交本层, 组合级仅30%兜底):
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

                // 峰值回撤 20% 评分双确认 (组合级 20% 清仓已移交本层, 组合级仅35%兜底):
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
                    var e = exit.orElse(null); if (e != null) { orders.add(e); ruleExited = true; break; }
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
                        && (pos.holdingDays(date) > VALUE_TRAP_CALENDAR_DAYS || fs < 30)) {
                    // 价值陷阱双确认: 亏损>25% 且 (持有超120交易日 或 基本面分<30) — 150天过慢(北京人力式阴跌5个月)
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("价值陷阱 亏损%.0f%% %d天 基本%.0f",
                            pos.returnPct()*100, pos.holdingDays(date), fs)));
                }
            }

            var exited = exitedCodes(orders);

            // 市况切换（2026-11-01）: 月K状态机 FULL（站上5月均线且上行 = 估值修复/上升期）
            // → 集中建仓（首仓 20%，与旧模型一致）；WAIT/PROBE（深跌/筑底）→ 垒砖摊薄。
            // 依据: 垒砖在 2024 深跌段把亏损从 -24.3% 收到 -12.4%，但在 2025 修复段跟不上
            // （+3.8% → -7.5%）— 两种建仓方式各有一段主场，按市况切换。
            boolean brickMode = BRICK_MODEL
                && snapshot.benchmarkMonthlyPhase() != MarketSnapshot.PHASE_FULL;

            // 建仓过程 V2 — 底仓试探 → 阶梯补仓(左侧) → aigu确认加仓(右侧):
            // 左侧阶梯: 观察期（15 交易日）后每再跌 15% 补一档, 最多 2 档,
            //   补仓量 = 单票上限 × (15% + 5%×(档-1))（约 3%/4% 净值）,
            //   档间至少间隔 5 交易日; 前提门: valueScore ≥ 55 且 fundamentalScore ≥ 55
            // 右侧 aigu: 持仓期最低价反弹 ≥10% 且 roadmapStage ≥ 60(洗盘/主升=吸筹转强) 且价值分 ≥65,
            //   加仓量 = 单票上限 × rightAddRatio (2% 净值) — 双确认, 只加一次
            if (defenseOn) {
                // 防守态: 只出不进（降仓已在上面执行），等回撤修复
            } else if (brickMode) {
                orders.addAll(brickOrders(date, snapshot, holdings, availableCash, todayRanked, exited));
            } else if (BRICK_MODEL) {
                orders.addAll(topUpOrders(date, snapshot, holdings, availableCash, todayRanked, exited));
            } else if (tp.ladderSteps() > 0) {
                double nav = nav(holdings, availableCash);
                for (Position pos : holdings) {
                    if (exited.contains(pos.code())) continue;
                    double price = snapshot.price(pos.code());
                    if (price <= 0) continue;
                    // 更新持仓期最低价
                    lowSinceEntry.merge(pos.code(), price, Math::min);
                    double dd = pos.returnPct();
                    double low = lowSinceEntry.getOrDefault(pos.code(), price);

                    // 左侧阶梯补仓: 每跌 10% 一档, 前提门 + 观察期 + 档间隔
                    if (dd < 0) {
                        int nextStep = ladderStepTaken.getOrDefault(pos.code(), 0) + 1;
                        int targetStep = (int) Math.min(tp.ladderSteps(), Math.floor(-dd / tp.ladderDrop()));
                        if (nextStep <= targetStep
                                && heldTradingDays.getOrDefault(pos.code(), 0) >= tp.ladderObserveTradingDays()
                                && daysSinceLadder.getOrDefault(pos.code(), 0) >= tp.ladderMinGapTradingDays()) {
                            var score = findScore(pos.code(), todayRanked);
                            if (score.isPresent()
                                    && score.get().valueScore() >= tp.ladderScoreMin()
                                    && score.get().fundamentalScore() >= tp.ladderFundMin()) {
                                double ratio = tp.ladderRatio() + tp.ladderRatioStep() * (nextStep - 1);
                                int lots = (int) Math.max(1, Math.floor(
                                    nav * (tp.singleMaxPct() / 100.0) * ratio / price / 100));
                                orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, 0,
                                    String.format("阶梯补仓 第%d/%d档 建仓跌%.0f%%",
                                        nextStep, tp.ladderSteps(), dd * 100), lots));
                                ladderStepTaken.put(pos.code(), nextStep);
                                daysSinceLadder.put(pos.code(), 0);
                                continue;
                            }
                        }
                    }

                    // 右侧 aigu 双确认加仓: 反弹≥10% + roadmapStage≥60 + 价值未变
                    if (price >= low * (1 + REVERSAL_BOUNCE)
                            && !addedRight.contains(pos.code())) {
                        var score = findScore(pos.code(), todayRanked);
                        if (score.isPresent()
                                && score.get().roadmapStage() >= tp.rightStageFloor()
                                && score.get().valueScore() >= tp.addScoreMin()
                                && score.get().fundamentalScore() >= tp.scoreFloor()) {
                            int lots = (int) Math.max(1, Math.floor(
                                nav * (tp.singleMaxPct() / 100.0) * tp.rightAddRatio() / price / 100));
                            orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, 0,
                                String.format("右侧aigu加仓 反弹%.0f%% 路线图%.0f",
                                    (price / low - 1) * 100, score.get().roadmapStage()), lots));
                            addedRight.add(pos.code());
                        }
                    }
                }
            }

            // 入场 — 月K大趋势状态机闸门:
            // WAIT空仓态 → 目标持仓上限 2 只, 首仓 0.8×（约 16% 净值试探）
            // PROBE试探态 → 上限 3 只, 首仓 1.0×（约 20%）
            // FULL确认态 → 不限制 (首仓约 20% 净值)
            int maxHold = Math.min(tp.holdCount(), targetCount);
            // 垒砖模型: 单票靠"砖"逐步建到上限, 不靠月K状态机压仓位 — 状态机只决定总仓上限
            if (brickMode) maxHold = Math.max(tp.holdCount(), BRICK_HOLD);
            int monthlyPhase = snapshot.benchmarkMonthlyPhase();
            double entrySizeFactor = 1.0;
            if (!brickMode && monthlyPhase == MarketSnapshot.PHASE_WAIT) {
                maxHold = Math.min(maxHold, tp.waitMaxHold());
                entrySizeFactor = tp.waitEntrySize();
            } else if (!brickMode && monthlyPhase == MarketSnapshot.PHASE_PROBE) {
                maxHold = Math.min(maxHold, tp.probeMaxHold());
                entrySizeFactor = tp.probeEntrySize();
            }
            int slots = maxHold - (int) holdings.stream().filter(p -> !exited.contains(p.code())).count();
            if (defenseOn) slots = 0;   // 防守态不开新仓
            for (StockScore s : todayRanked) {
                if (slots <= 0) break;
                // 已持有不重复买
                if (heldCodes.contains(s.code())) continue;
                if (s.valueScore() >= entryScoreGate(todayRanked)
                        && s.fundamentalScore() >= tp.entryFundMin()
                        && s.valuationScore() >= VALUATION_ENTRY_MIN) {
                    double price = snapshot.price(s.code());
                    if (price <= 0) continue;
                    // 艾古量价门控: 价跌量增=下跌中继不接; 价跌量缩=抛压枯竭吸筹区放行
                    if (snapshot.isKnifeFalling(s.code())) continue;
                    // 分时一票否决(日线代理): 放量+长上影收低/假突破的出货日不建仓
                    if (snapshot.isTrapDay(s.code())) continue;
                    // 卖出过的股票重进判定 — 仅低吸差价条件 (不追高), 约束持续到成功重进:
                    // 实测加过期窗口(90天)后长窗口收益恶化 — 旧卖出价约束天然阻止接回周期性输家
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
                    // 价值策略按目标仓位建仓: 首仓 = 单票上限 × 首仓比例 × 状态机乘数
                    // (默认 20%×100%=20%净值; WAIT 16% / PROBE 20%),
                    // 之后由"阶梯补仓 + aigu加仓"补足 (BacktestPortfolio 浮盈加仓已对 VALUE 关闭)
                    double nav = nav(holdings, availableCash);
                    double targetValue = brickMode
                        ? nav * BRICK_PCT
                        : nav * (tp.singleMaxPct() / 100.0) * tp.firstEntryRatio() * entrySizeFactor;
                    int targetLots = (int) Math.max(1, Math.floor(targetValue / price / 100));
                    double intendedCash = targetLots * price * 100;
                    orders.add(new Order.Enter(s.code(), s.name(), intendedCash, price, reason,
                        (int)s.valueScore(), targetLots));
                    if (brickMode) {
                        lastBrickPrice.put(s.code(), price);
                        bricks.put(s.code(), 1);
                        daysSinceBrick.put(s.code(), 0);
                    }
                    exitPrice.remove(s.code()); exitPeak.remove(s.code()); // 已重进，差价约束解除
                    heldCodes.add(s.code());
                    slots--;
                }
            }
        }
        return orders;
    }

    /**
     * 垒砖补仓 — 逆向价值的建仓骨架（-Dvalue.model=brick 开启）。
     *
     * <p>规则：持仓市值未到单票上限、砖数未满、且仍"便宜"（价值/基本面/估值三线同时达标）时，
     * 每再跌 {@link #BRICK_DROP} 补一砖（净值 {@link #BRICK_PCT}）。
     * 若当日出现 aigu 逆击（R2 有效逆击 / R4 双底突破，且未被否决），该砖乘以
     * {@link #BRICK_STRIKE_MUL} 并即时触发（不等跌幅条件）——这是"提高资金使用率"的那一条，
     * 只在仍低估的持仓上加，不改变"低位累计、摊低成本"的骨架。
     */
    private List<Order> brickOrders(LocalDate date, MarketSnapshot snapshot, List<Position> holdings,
                                    double availableCash, List<StockScore> todayRanked,
                                    Set<String> exited) {
        var orders = new ArrayList<Order>();
        double nav = nav(holdings, availableCash);
        if (nav <= 0) return orders;
        double singleCap = nav * (tp.singleMaxPct() / 100.0);
        for (Position pos : holdings) {
            if (exited.contains(pos.code())) continue;
            double price = snapshot.price(pos.code());
            if (price <= 0) continue;
            lowSinceEntry.merge(pos.code(), price, Math::min);

            var scoreOpt = findScore(pos.code(), todayRanked);
            if (scoreOpt.isEmpty()) continue;
            var score = scoreOpt.get();
            // 仍然便宜才补砖（价值陷阱的防线：分数掉了就不再加）
            if (score.valueScore() < BRICK_SCORE_MIN
                    || score.fundamentalScore() < BRICK_FUND_MIN
                    || score.valuationScore() < BRICK_VAL_MIN) continue;

            int done = bricks.getOrDefault(pos.code(), 0);
            if (done <= 0) {   // 老仓位（非本模型建仓）从 1 砖起算
                bricks.put(pos.code(), 1);
                lastBrickPrice.putIfAbsent(pos.code(), price);
                done = 1;
            }
            if (done >= BRICK_MAX) continue;
            if (pos.marketValue() >= singleCap) continue;
            if (daysSinceBrick.getOrDefault(pos.code(), 0) < BRICK_GAP_DAYS) continue;

            double lastPx = lastBrickPrice.getOrDefault(pos.code(), pos.avgCost());
            boolean dropBrick = lastPx > 0 && price <= lastPx * (1 - BRICK_DROP);
            boolean strike = strikeCooldown.getOrDefault(pos.code(), 0) == 0
                && counterStrike(date, pos.code());
            if (!dropBrick && !strike) continue;

            double budget = nav * BRICK_PCT * (strike ? BRICK_STRIKE_MUL : 1.0);
            budget = Math.min(budget, Math.max(0, singleCap - pos.marketValue()));
            budget = Math.min(budget, availableCash);
            int lots = (int) Math.floor(budget / price / 100);
            if (lots <= 0) continue;
            double invest = lots * 100.0 * price;
            if (invest > availableCash) continue;

            orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, 0,
                String.format("垒砖 第%d/%d砖%s 现价%.2f 上砖%.2f",
                    done + 1, BRICK_MAX, strike ? "(逆击×" + BRICK_STRIKE_MUL + ")" : "",
                    price, lastPx), lots));
            bricks.put(pos.code(), done + 1);
            lastBrickPrice.put(pos.code(), price);
            daysSinceBrick.put(pos.code(), 0);
            if (strike) strikeCooldown.put(pos.code(), BRICK_STRIKE_COOLDOWN);
            availableCash -= invest;
        }
        return orders;
    }

    /**
     * 修复期集中建仓 — 月K状态机进入 FULL（估值修复/上升）时，把垒砖期间建了一半的仓位
     * 一次补齐到目标仓位（单票上限 × firstEntryRatio），只对"仍然便宜"的持仓补一次。
     * 与垒砖的关系: 深跌段用砖摊成本，修复段用集中仓吃回归 — 同一条价值判断，不同建仓节奏。
     */
    private List<Order> topUpOrders(LocalDate date, MarketSnapshot snapshot, List<Position> holdings,
                                    double availableCash, List<StockScore> todayRanked,
                                    Set<String> exited) {
        var orders = new ArrayList<Order>();
        double nav = nav(holdings, availableCash);
        if (nav <= 0) return orders;
        double target = nav * (tp.singleMaxPct() / 100.0) * tp.firstEntryRatio();
        for (Position pos : holdings) {
            if (exited.contains(pos.code())) continue;
            if (bricks.getOrDefault(pos.code(), 0) >= BRICK_MAX) continue;   // 已补齐过
            double price = snapshot.price(pos.code());
            if (price <= 0) continue;
            var score = findScore(pos.code(), todayRanked);
            if (score.isEmpty()) continue;
            if (score.get().valueScore() < BRICK_SCORE_MIN
                    || score.get().fundamentalScore() < BRICK_FUND_MIN
                    || score.get().valuationScore() < BRICK_VAL_MIN) continue;
            double gapValue = target - pos.marketValue();
            if (gapValue < nav * BRICK_PCT * 0.5) { bricks.put(pos.code(), BRICK_MAX); continue; }
            double budget = Math.min(Math.min(gapValue, nav * BRICK_PCT * 3), availableCash);
            int lots = (int) Math.floor(budget / price / 100);
            if (lots <= 0) continue;
            double invest = lots * 100.0 * price;
            if (invest > availableCash) continue;
            orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, 0,
                String.format("修复期补齐 目标%.0f%% 现价%.2f", tp.singleMaxPct() * tp.firstEntryRatio(), price), lots));
            bricks.put(pos.code(), BRICK_MAX);
            lastBrickPrice.put(pos.code(), price);
            daysSinceBrick.put(pos.code(), 0);
            availableCash -= invest;
        }
        return orders;
    }

    /** aigu 逆击判定（R2 有效逆击 / R4 双底突破，且未被否决）。无 K 线入口时恒 false。 */
    private boolean counterStrike(LocalDate date, String code) {
        if (klineStore == null) return false;
        try {
            var bars = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                date.minusDays(200), date, KLineStore.ADJUST_QFQ, date);
            if (bars == null || bars.size() < 80) return false;
            var sig = AiguSignalDetector.detect(bars);
            return sig.entryTriggered() && !sig.vetoed();
        } catch (RuntimeException e) {
            if (e instanceof KLineStore.AdjustmentMismatchException
                || e instanceof KLineStore.FactorCoverageException) throw e;
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** 入场价值分门槛 — 分位门开启时取"截面分位值"，否则用绝对门槛。 */
    private double entryScoreGate(List<StockScore> ranked) {
        return ENTRY_PCT > 0
            ? Math.max(ENTRY_PCT_FLOOR, quantileValue(ranked, ENTRY_PCT))
            : tp.entryValueMin();
    }

    /** 取截面 valueScore 的 p 分位（0-1），列表为空回落地板分。 */
    private static double quantileValue(List<StockScore> ranked, double p) {
        if (ranked == null || ranked.isEmpty()) return Double.parseDouble(
            com.jujin.harness.market.CalibrationSettings.str("value.entryPctFloor", "45"));
        double[] vs = ranked.stream().mapToDouble(StockScore::valueScore).sorted().toArray();
        int idx = (int) Math.min(vs.length - 1, Math.max(0, Math.round(p * (vs.length - 1))));
        return vs[idx];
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
