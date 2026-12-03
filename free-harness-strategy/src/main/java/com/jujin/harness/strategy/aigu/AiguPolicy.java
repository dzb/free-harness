package com.jujin.harness.strategy.aigu;

import com.jujin.harness.market.CalibrationSettings;
import com.jujin.harness.market.indicator.AiguConfig;
import com.jujin.harness.market.indicator.AiguSignal;
import com.jujin.harness.strategy.aigu2.Aigu2Params;

/**
 * 艾古策略 policy — 两个 preset 的全部差异都在这里，引擎本身不再读具体策略的系统属性。
 *
 * <p>{@link #production(AiguTradeParams)} 必须逐项复现旧 aigu；
 * {@link #research(Aigu2Params)} 必须逐项复现旧 aigu2。任何“合并优势”的新行为都应先新增
 * 显式字段并经过回测验证，不能直接改 preset。
 */
public record AiguPolicy(
    String id,
    AiguTradeParams params,
    AiguConfig framework,
    AiguConfig weakFramework,          // nullable：phase2 弱市档
    boolean researchFlow,              // aigu2 的单次扫描/排序/退出流
    boolean momentumExit,              // aigu 的动量反转出场
    boolean lossPause,                 // aigu 的 3 连亏暂停
    boolean trimRetainHeld,            // aigu2 每日 retainAll；aigu 靠消失反推
    boolean segmentedTakeProfit,       // +10%/+20% 分段减仓（右尾捕获的主要约束之一）
    boolean rankByAiguScore,           // aigu2 用 aiguScore，aigu 用 compositeFor
    boolean weakTimingHalf,            // aigu 的 40–50 弱择时首仓减半
    double weakTimingHalfBelow,
    int phase2WeakRegimeMax,
    double phase2WeakTimingBelow,
    double timingFloor,                // 市况择时下限（默认 40）
    int minTriggeredBreadth,           // 触发广度下限（默认 5）
    boolean capitulationR2,            // 研究开关：低 timing + 高 breadth 时只放行 R2
    int capitulationBreadth,
    int capitulationScanTopN,          // 危机例外单独放宽扫描深度（R2 常在 top50 之外）
    boolean regime0Risk,
    double regime0TrailPct,
    int regime0TimeStopDays,
    double regime0ProfitFloor,
    boolean riskBudget,
    double riskWarnDd,
    double riskSevereDd,
    double riskWarnScale,
    double riskSevereScale,
    boolean frameworkExitVeto,         // aigu：framework mode 的 exitOnVeto
    boolean frameworkExitShort,        // aigu：framework mode 的 exitOnShort
    boolean researchExitVeto,          // aigu2：仅出货日/空头逆击
    double minSignalConfidence,        // aigu2
    java.util.Set<AiguSignal.AiguRule> allowedRules, // 空 = 全部
    double ruleBonus,                  // R2/R8 排序加成（研究）
    String etsPrefix                   // aigu.* / aigu2.*
) {

    public static AiguPolicy production(AiguTradeParams params) {
        var base = AiguConfig.byMode(System.getProperty("aigu.framework.mode", "calibrated"));
        boolean phase2 = Boolean.parseBoolean(
            System.getProperty(AiguEngine.PHASE2_OVERHEAD_KEY, "false"));
        var weak = phase2 ? AiguConfig.withOverheadCaution(base) : null;
        return new AiguPolicy(
            "aigu", params, base, weak,
            false, true, true, false,
            Boolean.parseBoolean(System.getProperty(AiguEngine.SEGMENTED_TRIMS_KEY, "true")),
            false,
            true,
            CalibrationSettings.num(AiguEngine.WEAK_TIMING_HALF_KEY, 0),
            Integer.getInteger(AiguEngine.PHASE2_WEAK_REGIME_KEY, 1),
            CalibrationSettings.num(AiguEngine.PHASE2_WEAK_TIMING_KEY, 50),
            CalibrationSettings.num(AiguEngine.TIMING_FLOOR_KEY, 40),
            CalibrationSettings.intNum(AiguEngine.MIN_BREADTH_KEY, 5),
            Boolean.parseBoolean(System.getProperty(AiguEngine.CAPITULATION_R2_KEY, "false")),
            Integer.getInteger(AiguEngine.CAPITULATION_BREADTH_KEY, 20),
            Integer.getInteger(AiguEngine.CAPITULATION_SCAN_KEY, 200),
            Boolean.parseBoolean(System.getProperty(AiguEngine.REGIME0_RISK_KEY, "false")),
            CalibrationSettings.num(AiguEngine.REGIME0_TRAIL_KEY, 0.05),
            CalibrationSettings.intNum(AiguEngine.REGIME0_TIMESTOP_KEY, 20),
            CalibrationSettings.num(AiguEngine.REGIME0_FLOOR_KEY, 0.03),
            Boolean.parseBoolean(System.getProperty(AiguEngine.RISK_BUDGET_KEY, "false")),
            CalibrationSettings.num(AiguEngine.RISK_BUDGET_WARN_DD_KEY, 0.06),
            CalibrationSettings.num(AiguEngine.RISK_BUDGET_SEVERE_DD_KEY, 0.12),
            CalibrationSettings.num(AiguEngine.RISK_BUDGET_WARN_SCALE_KEY, 0.5),
            CalibrationSettings.num(AiguEngine.RISK_BUDGET_SEVERE_SCALE_KEY, 0.25),
            base.filters().exitOnVeto(), base.filters().exitOnShort(),
            false,
            CalibrationSettings.num("aigu.minSignalConfidence", 0),
            parseRules(System.getProperty(AiguEngine.ALLOWED_RULES_KEY, "")),
            CalibrationSettings.num(AiguEngine.RULE_BONUS_KEY, 0),
            "aigu");
    }

    public static AiguPolicy research(Aigu2Params p) {
        var base = AiguConfig.calibrated();
        var framework = AiguEngine.aigu2Config(base);
        var params = new AiguTradeParams(
            p.holdCount(), p.singleMaxPct(), p.cashBufferPct(), p.firstEntryPct(),
            p.stopLoss(), p.trailing(), p.trailingExit(), p.maxHoldingCalendarDays(),
            p.scanTopN());
        boolean exitVeto = Boolean.parseBoolean(
            System.getProperty(AiguEngine.RESEARCH_EXIT_VETO_KEY, "false"));
        return new AiguPolicy(
            "aigu2", params, framework, null,
            true, false, false, true, true, true,
            false, 0,
            1, 50,
            40, 5, false, 20, 200,
            false, 0.05, 20, 0.03,
            Boolean.parseBoolean(System.getProperty(AiguEngine.RESEARCH_RISK_BUDGET_KEY, "false")),
            CalibrationSettings.num(AiguEngine.RESEARCH_RISK_WARN_DD_KEY, 0.06),
            CalibrationSettings.num(AiguEngine.RESEARCH_RISK_SEVERE_DD_KEY, 0.12),
            CalibrationSettings.num(AiguEngine.RESEARCH_RISK_WARN_SCALE_KEY, 0.5),
            CalibrationSettings.num(AiguEngine.RESEARCH_RISK_SEVERE_SCALE_KEY, 0.25),
            false, false, exitVeto, p.minSignalConfidence(),
            java.util.Set.of(), 0,
            "aigu2");
    }

    /** 兼容 r2/r8 简写；空串 = 不限制。 */
    private static java.util.Set<AiguSignal.AiguRule> parseRules(String raw) {
        if (raw == null || raw.isBlank()) return java.util.Set.of();
        var out = java.util.EnumSet.noneOf(AiguSignal.AiguRule.class);
        for (String part : raw.split(",")) {
            String t = part.trim().toUpperCase();
            if (t.isEmpty()) continue;
            out.add(switch (t) {
                case "R2" -> AiguSignal.AiguRule.R2_BULL_REVERSAL;
                case "R4" -> AiguSignal.AiguRule.R4_DOUBLE_BOTTOM;
                case "R8" -> AiguSignal.AiguRule.R8_HEALTHY_EXHAUST;
                default -> AiguSignal.AiguRule.valueOf(t);
            });
        }
        return java.util.Set.copyOf(out);
    }

    /** 兼容旧测试/诊断：aigu2 的框架配置。 */
    public static AiguConfig aigu2Config() {
        return AiguEngine.aigu2Config(AiguConfig.calibrated());
    }

    /** aigu2 的持仓否决只认出货日/空头逆击。 */
    public static AiguSignal.AiguRule researchExitRule(
            com.jujin.harness.market.indicator.AiguAssessment a) {
        return AiguEngine.researchExitRule(a);
    }
}
