package com.jujin.agent.backtest;

/**
 * 统一策略参数 — 一套参数、两套执行(回测 + paper 实盘)、同一物理约束。
 *
 * <p>合并此前散落在三策略的 hardcode 常量 + TechScoreUtil/TimingScoreUtil 的形状阈值。
 * 默认值严格等于现状 hardcode 值(回归保护: 改动后默认行为必须与现状一致)。
 * 风格参数取自用户 {@code InvestStyleProfile.RiskProfile} 教义(单票上限 30/15/20),
 * 不引入 backtest→analyst 模块依赖(数值在此镜像, 非引用)。
 *
 * <h3>正交拆分</h3>
 * <ul>
 *   <li>{@link FactorParams} — 四维基础分 + 特色因子(PEG/出版延迟) + 择时客观层 的形状阈值</li>
 *   <li>{@link TradeParams} — 出场时机(5类) + 仓位(单票上限/缓冲/渐进建仓) + 特色因子(凯利/板块/越跌越买/永不空仓)</li>
 *   <li>{@link TimingPolicy} — 择时哲学 DIRECTIONAL(动量跟趋势) / CONTRARIAN(价值逆向) / NEUTRAL(GARP保底仓)</li>
 * </ul>
 */
public record StrategyParams(
    String        strategyId,
    double[]      factorWeights,   // [tech, fund, sent, flow]
    FactorParams  factor,
    TradeParams   trade,
    TimingPolicy  timing
) {

    /** 按风格构造默认参数(= 现状 hardcode 值, 回归保护)。 */
    public static StrategyParams defaultsFor(String strategyId) {
        return switch (strategyId == null ? "" : strategyId.toLowerCase()) {
            case "value", "valuecontrarian" -> value();
            case "garp", "growth"           -> garp();
            default                         -> momentum();   // momentum/trend 默认
        };
    }

    /** 序列化为 JSON(供 save 与 /api 调试)。 */
    public java.util.LinkedHashMap<String, Object> toJson() {
        var o = new java.util.LinkedHashMap<String, Object>();
        o.put("strategyId", strategyId);
        o.put("factorWeights", factorWeights);
        return o;
    }

    // ═══════════════════════════════════════════════════════════════
    // 三风格默认参数 (数值镜像自 InvestStyleProfile.RiskProfile 与三策略 hardcode)
    // ═══════════════════════════════════════════════════════════════

    /** 动量: 选股池10→持仓≤5,不设单票上限,强票自然涨大,去弱留强。 */
    public static StrategyParams momentum() {
        return new StrategyParams(
            "momentum",
            new double[]{0.28, 0.20, 0.32, 0.20},
            FactorParams.momentum(),
            TradeParams.momentum(),
            TimingPolicy.trendAware()
        );
    }

    /** 价值: 选股池10→持仓≤5,集中持有,确认期20天,越跌越买。单票上限20%,缓冲15%。 */
    public static StrategyParams value() {
        return new StrategyParams(
            "value",
            new double[]{0.10, 0.60, 0.10, 0.20},
            FactorParams.value(),
            TradeParams.value(),
            TimingPolicy.contrarian()
        );
    }

    /** GARP: 选股池10→持仓≤5, 确认期15天, 1.5月审视, 单票上限15%。 */
    public static StrategyParams garp() {
        return new StrategyParams(
            "garp",
            new double[]{0.30, 0.40, 0.15, 0.15},
            FactorParams.garp(),
            TradeParams.garp(),
            TimingPolicy.neutral()
        );
    }

    // ═══════════════════════════════════════════════════════════════
    // 因子形状参数 (初版少量暴露, 其余写死于 TechScoreUtil/TimingScoreUtil)
    // ═══════════════════════════════════════════════════════════════

    public record FactorParams(
        double rsiOverbought,         // RSI 超买阈值 (>此值扣过热) 默认70
        double momentumLookbackStrong,// chg5d 强势阈值 默认5
        double liquidityFloor,        // 流动性/换手地板 (scoreLiquidity 用) 默认0
        int    scoreRefreshInterval,  // 评分刷新间隔(交易日) 动量5/GARP5(每周刷新)/价值20(基本面低频)
        int    publishLagDays,        // 基本面出版延迟(仅价值): 报告日+此天才视为公布 默认0
        TimingParams timingParams     // 择时客观层(指数趋势/回撤/波动率) 形状阈值
    ) {
        public static FactorParams momentum() { return new FactorParams(70, 5, 0, 5, 0, TimingParams.DEFAULT); }
        public static FactorParams value()   { return new FactorParams(70, 5, 0, 20, 90, TimingParams.DEFAULT); }
        public static FactorParams garp()    { return new FactorParams(70, 5, 0, 5, 0, TimingParams.DEFAULT); }
    }

    /** 择时客观层: 指数趋势/回撤/波动率的评估阈值(三风格共用同一客观评估)。 */
    public record TimingParams(
        int maShort, int maMid, int maLong,    // MA 周期 默认 10/20/60
        double[] ddUpBands,   // 回撤分档(深度→加分): {0.05,+15, 0.10,+5}
        double[] ddDownBands, // 回撤分档(深度→扣分): {0.15,-10, 0.20,-20}
        double[] volBands,    // 波动率分档: {0.15,+15, 0.25,+5, 0.30,-5, 0.40,-15}
        double[] volRatioBands // 量比分档: {1.5,+8, 1.0,+3, 0.5,-3}
    ) {
        public static final TimingParams DEFAULT = new TimingParams(
            10, 20, 60,
            new double[]{0.05, 15, 0.10, 5},
            new double[]{0.15, -10, 0.20, -20},
            new double[]{0.15, 15, 0.25, 5, 0.30, -5, 0.40, -15},
            new double[]{1.5, 8, 1.0, 3, 0.5, -3}
        );
    }

    // ═══════════════════════════════════════════════════════════════
    // 交易参数 (出场 + 仓位 + 特色因子), 每风格一份
    // ═══════════════════════════════════════════════════════════════

    public record TradeParams(
        String  strategyId,
        int     topN,                 // 选股池大小(展示给用户)
        int     holdCount,            // 实际持仓数(≤ topN,独立于选股池)
        double  singleMaxPct,         // 单票目标上限% (镜像 RiskProfile.maxPositionPct)
        double  cashBufferPct,        // 账户级机动现金缓冲%
        double  firstEntryRatio,      // 首仓占目标比例 (买入慢)
        double  scaleStep,            // 确认加仓步进占目标比例
        int     confirmDays,          // 进场确认期(交易日):首仓→观察→补满
        boolean rebalanceCalendar,    // false=固定周期只复盘不机械再平衡
        boolean forceFill,            // false=无好机会可空仓(动量)
        // —— 出场时机 (5类) ——
        boolean noHardStop,           // GARP: 无硬止损
        double  stopLoss,             // 价格硬止损
        double  takeProfit,           // 价格止盈
        double  signalFloor,          // 个股信号反转(动量分/基本面分/garp分跌破)
        int     rankFloor,            // 动量排名坠落
        double  scoreFloor,           // 价值/GARP 评分破位
        // —— 价值越跌越买(加仓侧, 非出场) ——
        double  addDrawdown, double addScoreMin, double addRatio,
        int     entryValueMin, int entryFundMin,  // 价值双门控
        double  entryGate,            // 通用入场门控(动量/garp 单分阈值)
        // —— GARP 时间止损/换股 ——
        int     minHolding, int maxHolding, int reviewInterval, double replaceDelta,
        // —— 动量特色 ——
        double  kellyFilter,          // 凯利过滤(正期望才进)
        double  sectorBoostMin, double sectorBoostMax, // 板块热度补正区间
        int     weakCutCount,         // 去弱留强:每轮砍掉最弱的几只
        double  trailingDrawdown      // 盈利持仓峰值回撤阈值(双确认出场)
    ) {
        public static TradeParams momentum() {
            return new TradeParams("momentum", 10, 5, 100, 0, 0.5, 0.5, 3, false, false,
                false, 0.10, 0.25, 35, 999, 40,
                -0.10, 65, 0.5, 0, 0, 58,
                0, 0, 30, 15,
                0.05, -3, 5, 1, 0.20);
        }
        public static TradeParams value() {
            return new TradeParams("value", 10, 5, 20, 15, 0.5, 0.5, 20, false, false,
                true, 0, 0.50, 0, 0, 40,
                -0.30, 65, 0.5, 55, 40, 0,
                0, 0, 30, 15,
                0, 0, 0, 0, 0);
        }
        public static TradeParams garp() {
            return new TradeParams("garp", 10, 5, 15, 5, 0.6, 0.5, 15, false, false,
                true, 0, 0.30, 0, 0, 35,
                0, 0, 0, 0, 0, 35,
                45, 150, 45, 20,
                0, 0, 0, 0, 0);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 择时哲学 (应对层, 按风格分化)
    // ═══════════════════════════════════════════════════════════════

    public enum TimingMode { DIRECTIONAL, CONTRARIAN, NEUTRAL, TREND_AWARE }

    public record TimingPolicy(
        TimingMode mode,
        double[] directionalBands,   // DIRECTIONAL/NEUTRAL: {t5,t3,t1, minSlot}
        double   contrarianDeepBear, // CONTRARIAN: 60日回撤>此值=深熊开仓窗口 默认0.25
        double   contrarianMild,     // 轻度回撤阈值 默认0.15
        int[]    contrarianSlots     // {常态, 轻度, 深熊} 目标仓位 默认 {3,4,5}
    ) {
        /** 动量: 跟趋势,4档+保底1只永不空仓。75→5, 60→3, 40→1, else→1 */
        public static TimingPolicy directional() {
            return new TimingPolicy(TimingMode.DIRECTIONAL,
                new double[]{75, 60, 40, 1}, 0.25, 0.15, new int[]{3, 4, 5});
        }
        /** 动量趋势研判: 强势满仓,弱势空仓。65→5, 50→3, 40→1, else→0 */
        public static TimingPolicy trendAware() {
            return new TimingPolicy(TimingMode.TREND_AWARE,
                new double[]{65, 50, 40, 0}, 0.25, 0.15, new int[]{3, 4, 5});
        }
        /** 价值: 逆向, 指数越弱/回撤越深→可部署越多. A股深熊窗口右移>25%。 */
        public static TimingPolicy contrarian() {
            return new TimingPolicy(TimingMode.CONTRARIAN,
                new double[]{75, 60, 45, 0}, 0.25, 0.15, new int[]{3, 4, 5});
        }
        /** GARP: 中性, 保底3只分散, 强势5只 (65/35→5/3, floor=3)。 */
        public static TimingPolicy neutral() {
            return new TimingPolicy(TimingMode.NEUTRAL,
                new double[]{65, 35, 20, 3}, 0.25, 0.15, new int[]{3, 4, 5});
        }

        /** 由市场状态分 + 60日回撤深度 → 目标持仓数。 */
        public int targetCount(double timingScore, double drawdownDepth) {
            return switch (mode) {
                // DIRECTIONAL: 4档+保底1只。75→5, 60→3, 40→1, else→1(永不空仓)
                case DIRECTIONAL -> {
                    int[] targets = {5, 3, 1, 1};
                    for (int i = 0; i < directionalBands.length && i < targets.length; i++) {
                        if (timingScore >= directionalBands[i]) yield targets[i];
                    }
                    yield 1; // 永不空仓
                }
                // TREND_AWARE: 趋势强势满仓,弱势空仓。65→5, 50→3, 40→1, else→0
                case TREND_AWARE -> {
                    int[] targets = {5, 3, 1, 0};
                    for (int i = 0; i < directionalBands.length && i < targets.length; i++) {
                        if (timingScore >= directionalBands[i]) yield targets[i];
                    }
                    yield 0; // 弱趋势→空仓等待
                }
                case NEUTRAL     -> slotFor(timingScore, 65, 35, 20, 3, 3);  // GARP: ≥3只分散
                case CONTRARIAN  -> {
                    // 逆向: 回撤越深→越多; 常态不下于3
                    if (drawdownDepth > contrarianDeepBear) yield contrarianSlots[2]; // 深熊5
                    if (drawdownDepth > contrarianMild)    yield contrarianSlots[1]; // 轻度4
                    yield contrarianSlots[0];                                            // 常态3
                }
            };
        }

        private static int slotFor(double score, double t5, double t3, double t1,
                                    int t1Slot, int floor) {
            if (score >= t5) return 5;
            if (score >= t3) return 3;
            if (score >= t1) return t1Slot;
            return floor;
        }
    }
}
