package com.jujin.harness.market.indicator;

import com.jujin.harness.market.indicator.AiguSignal.AiguRule;
import java.util.Set;

/**
 * 艾古框架阈值配置 — 框架与"策略参数"分离的唯一位置。
 *
 * <p>三套预设，用途不同：
 * <ul>
 *   <li>{@link #calibrated()} — **当前回测定稿**的阈值（R2 0.6/1.5 等），
 *       保证重构后策略行为逐笔对齐，是 A/B 的基线</li>
 *   <li>{@link #theory()} — 原文给出的量化阈值（R2 实体&gt;0.7、量比&gt;2 等），
 *       用于检验"照原文做"与"校准值"的差异</li>
 *   <li>{@link #framework()} — 定稿结构：触发链沿用校准值（证据优先），
 *       叠加原文里从未接入的规则（R3/R5/R6/R7 作为观察项）、抛压地图与清晰性检查</li>
 * </ul>
 *
 * <p>修改阈值必须同步 docs/aigu-framework.md 并在 CHANGELOG 登记回测结果。
 */
public record AiguConfig(
    Primitives primitives,
    Rules rules,
    Filters filters,
    Set<AiguRule> extraTriggers
) {

    /** 基元窗口。 */
    public record Primitives(
        int profitLookback,     // 获利盘 P 的筹码窗口
        int profitHalfLife,     // 筹码衰减半衰期
        int rsiPeriod,
        int volumeMa,           // 量比均量窗口
        int boxLookback,        // 盘整箱体默认窗口
        int waveLookback,       // 波浪窗口
        double waveMinSwing,    // 最小摆动（5%）
        int pressureLookback,   // 抛压地图窗口
        int positionLookback    // 52周位置窗口
    ) {
        public static Primitives defaults() {
            return new Primitives(120, 40, 14, 20, 15, 120, 0.05, 250, 250);
        }

        /** 基线：不算抛压地图（重构前没有这个基元，保持逐笔等价与同等开销）。 */
        public static Primitives calibrated() {
            return new Primitives(120, 40, 14, 20, 15, 120, 0.05, 0, 250);
        }
    }

    /** 规则阈值。 */
    public record Rules(
        // R1 震荡放量盘整
        int r1Lookback, double r1BoxWidthMin, double r1VolRatioMin, boolean r1RequireSustained,
        // R2 有效逆击
        double r2BodyMin, double r2VolMin, int r2TrendLookback,
        // R3 超买区回吐完成
        double r3GapMin, double r3VolMin, double r3BoxWidthMax, double r3OverboughtRsi,
        // R4 双底/头肩底
        int r4MinGap, int r4MaxGap, double r4LowDiffMax, double r4DepthMax, double r4VolMin,
        boolean r4RequireSwingLows, boolean r4RequireAsymmetry,
        // R5 三浪
        double r5MinConfidence,
        // R6 次新股
        int r6MaxListedBars, double r6BodyMin, double r6VolMin,
        // R7 超买再放量
        int r7Window, double r7RsiMin, double r7ProfitMin, double r7VolSpike,
        // R8 缩量下跌
        int r8Lookback, double r8DropMin, double r8VolMax
    ) {
        public static Rules calibrated() {
            return new Rules(
                15, 0.12, 1.20, false,
                0.60, 1.50, 10,
                0.02, 1.20, 0.15, 65,
                10, 40, 0.03, 0.40, 1.80, false, false,
                55,
                60, 0.50, 1.20,
                10, 70, 0.80, 1.50,
                20, 0.08, 1.20);
        }

        /**
         * 定稿结构：校准阈值 + R1 的两处修正。
         * <ul>
         *   <li>R1 只看**之前**三根的量（当天放量属于触发日，不能反过来当滞涨否决），
         *       且只否决箱体中段的滞涨（价格已到箱体上沿附近更可能是突破启动）</li>
         *   <li>R4 的"摆动低点"要求实测把全部双底触发都杀光（2025-01~04 广度 0），
         *       暂不进入定稿；标志保留在 {@link #theory()} 里供后续样本外复核</li>
         * </ul>
         */
        public static Rules framework() {
            return new Rules(
                15, 0.12, 1.20, true,
                0.60, 1.50, 10,
                0.02, 1.20, 0.15, 65,
                10, 40, 0.03, 0.40, 1.80, false, false,
                55,
                60, 0.50, 1.20,
                10, 70, 0.80, 1.50,
                20, 0.08, 1.20);
        }

        public static Rules theory() {
            return new Rules(
                15, 0.10, 1.50, true,
                0.70, 2.00, 10,
                0.02, 1.20, 0.15, 65,
                10, 35, 0.03, 0.40, 1.80, true, true,
                55,
                60, 0.50, 1.20,
                10, 70, 0.80, 1.50,
                20, 0.08, 1.00);
        }
    }

    /** 否决/过滤开关。 */
    public record Filters(
        int minBars,
        boolean distributionVeto,
        boolean accelTopVeto,
        boolean bearishStrikeVeto,
        boolean overheadVeto,
        double overheadNearPct,
        double overheadShareMin,
        boolean shortMirror,
        boolean clarityGate,
        boolean exitOnVeto,
        boolean exitOnShort,
        /**
         * 黄牌-only：加速赶顶 / 多头耗尽 / 上方抛压只进 cautions（扣置信度、降仓位），
         * 永不硬否决；同时不启用空头反转/双顶的硬否决。Phase 1 消融用。
         */
        boolean cautionOnly,
        /**
         * 仅上方抛压作黄牌（Phase 2 弱市档）：只把 overheadPressure 记入 cautions，
         * 不评估加速顶/多头耗尽，也不硬否决。
         */
        boolean overheadCautionOnly
    ) {
        public static Filters calibrated() {
            // 与重构前 AiguSignalDetector.vetoed() 完全一致：
            // 只否决 R1/空头逆击/出货日；加速赶顶与空头镜像此前都**没有**进入否决
            return new Filters(60, true, false, true,
                false, 0.05, 0.03, false, false, false, false, false, false);
        }

        public static Filters theory() {
            return new Filters(60, true, true, true,
                true, 0.05, 0.03, true, true, true, false, false, false);
        }
    }

    /** 当前定稿阈值 — 重构前策略的逐笔等价基线。 */
    public static AiguConfig calibrated() {
        return new AiguConfig(Primitives.calibrated(), Rules.calibrated(),
            Filters.calibrated(), Set.of());
    }

    /**
     * 诊断/研究用：calibrated 的规则与过滤**完全不变**，只额外计算 250 日抛压图。
     *
     * <p>解决"calibrated 看不到上方筹码"的问题：交易默认仍是 calibrated 且不建图，
     * 需要看抛压证据时用本预设；过滤开关保持 calibrated，所以不会因此产生否决/离场。
     */
    public static AiguConfig calibratedPressure() {
        var base = calibrated();
        var p = base.primitives();
        var primitives = new Primitives(
            p.profitLookback(), p.profitHalfLife(), p.rsiPeriod(), p.volumeMa(),
            p.boxLookback(), p.waveLookback(), p.waveMinSwing(), 250, p.positionLookback());
        return new AiguConfig(primitives, base.rules(), base.filters(), base.extraTriggers());
    }

    /** 原文量化阈值 — 用于对照实验。 */
    public static AiguConfig theory() {
        return new AiguConfig(Primitives.defaults(), Rules.theory(),
            Filters.theory(), Set.of(AiguRule.R3_SHAKEOUT_DONE, AiguRule.R6_IPO_PATTERN,
                AiguRule.R7_STRONG_BULL));
    }

    /** 定稿结构：校准触发链 + 新规则观察 + 抛压地图/清晰性过滤。 */
    public static AiguConfig framework() {
        // 结构性修正版：保留校准触发链（R2/R4/R8），叠加
        // R1 自否决修复、上方抛压/加速赶顶/多头耗尽的风险降档、空头反转否决。
        // R3/R6/R7 仅观察（证据不足），否决离场默认关闭（实测见 docs/aigu-framework.md §9）。
        return new AiguConfig(Primitives.defaults(), Rules.framework(),
            new Filters(60, true, true, true, true, 0.05, 0.03, true, false, false, false, false, false),
            Set.of());
    }

    /** 弱市档：只把上方抛压当作黄牌（Phase 2 分段实验用，策略按 regime 切换）。 */
    public static AiguConfig overheadCaution() {
        return withOverheadCaution(calibrated());
    }

    /**
     * 在给定配置上把"上方抛压"改成仅黄牌（Phase 2 弱市档）：
     * 保留原基元/规则/触发集合，只替换风险过滤开关。
     */
    public static AiguConfig withOverheadCaution(AiguConfig base) {
        var f = base.filters();
        // 抛压黄牌依赖量能分布；calibrated 的 pressureLookback=0（不建图），这里强制打开
        var p = base.primitives();
        var primitives = p.pressureLookback() > 0 ? p
            : new Primitives(p.profitLookback(), p.profitHalfLife(), p.rsiPeriod(), p.volumeMa(),
                p.boxLookback(), p.waveLookback(), p.waveMinSwing(), 250, p.positionLookback());
        return new AiguConfig(primitives, base.rules(),
            new Filters(f.minBars(), f.distributionVeto(), f.accelTopVeto(), f.bearishStrikeVeto(),
                false, f.overheadNearPct(), f.overheadShareMin(), f.shortMirror(), f.clarityGate(),
                f.exitOnVeto(), f.exitOnShort(), f.cautionOnly(), true),
            base.extraTriggers());
    }

    /** 按模式名取预设；未知值回落到 calibrated（宁可保守，不静默换策略）。 */
    public static AiguConfig byMode(String mode) {
        if (mode == null) return calibrated();
        return switch (mode.toLowerCase().strip()) {
            case "framework" -> framework();
            // 消融实验：只开 R1 自否决修复（其余保持校准）
            case "framework-r1" -> new AiguConfig(Primitives.defaults(),
                Rules.framework(), Filters.calibrated(), Set.of());
            // 消融实验：只开风险降档/空头镜像（R1 保持校准）
            case "framework-risks" -> new AiguConfig(Primitives.defaults(),
                Rules.calibrated(), new Filters(60, true, true, true, true, 0.05, 0.03,
                    true, false, false, false, false, false), Set.of());
            // 消融实验：只开空头镜像 + 空头信号离场（不碰 R1/抛压）
            case "framework-shortexit" -> new AiguConfig(Primitives.defaults(),
                Rules.calibrated(), new Filters(60, true, false, true, false, 0.05, 0.03,
                    true, false, false, true, false, false), Set.of());
            // Phase 1 消融：空头镜像**只否决新开仓**（不砍持仓、不碰 R1/抛压/黄牌）
            case "framework-shortmirror" -> new AiguConfig(Primitives.defaults(),
                Rules.calibrated(), new Filters(60, true, false, true, false, 0.05, 0.03,
                    true, false, false, false, false, false), Set.of());
            // Phase 1 消融：黄牌-only（加速顶/多头耗尽/上方抛压只扣置信度，不否决）
            case "framework-caution" -> new AiguConfig(Primitives.defaults(),
                Rules.calibrated(), new Filters(60, true, false, true, false, 0.05, 0.03,
                    false, false, false, false, true, false), Set.of());
            // Phase 1 消融：只开上方抛压（弱触发硬否决 / 强触发黄牌）
            case "framework-overhead" -> new AiguConfig(Primitives.defaults(),
                Rules.calibrated(), new Filters(60, true, false, true, true, 0.05, 0.03,
                    false, false, false, false, false, false), Set.of());
            // Phase 1 消融：只把上方抛压当黄牌（无 regime 门控；Phase 2 由策略按 regime 选）
            case "framework-overhead-caution" -> overheadCaution();
            // 诊断/研究：calibrated 规则 + 250 日抛压图（不改过滤/离场）
            case "calibrated-pressure", "calibrated+pressure" -> calibratedPressure();
            case "theory" -> theory();
            default -> calibrated();
        };
    }

    public boolean triggerEnabled(AiguRule rule) {
        return switch (rule) {
            case R2_BULL_REVERSAL, R4_DOUBLE_BOTTOM, R8_HEALTHY_EXHAUST -> true;
            default -> extraTriggers.contains(rule);
        };
    }
}
