package com.jujin.agent.analyst;

import java.util.*;
import com.jujin.agent.analyst.InvestStyleProfile;
import com.jujin.agent.analyst.analyst.AnalystFundamentals;
import com.jujin.agent.analyst.analyst.AnalystHotMoney;
import com.jujin.agent.analyst.analyst.AnalystLockup;
import com.jujin.agent.analyst.analyst.AnalystMarket;
import com.jujin.agent.analyst.analyst.AnalystNews;
import com.jujin.agent.analyst.analyst.AnalystPolicy;
import com.jujin.agent.analyst.analyst.AnalystSentiment;

/**
 * Investment style profile — the agent's "soul".
 * <p>
 * Each profile defines a decision framework, observation weights,
 * risk tolerance, and position approach. Injected into Manager,
 * Plan, and PM prompts to personalise the entire analysis pipeline.
 */
public record InvestStyleProfile(
    String id,              // "momentum", "value", "garp", "quant"
    String label,           // 趋势动量, 价值逆向, 成长GARP, 量化对冲
    String patron,          // 代表人物
    String coreBelief,      // 核心理念 (injected into prompts as system preamble)
    String decisionFrame,   // 决策框架 (what to prioritize)
    Map<String, Double> analystWeights, // analyst report weight multipliers
    RiskProfile risk,
    TimeProfile time,
    String adviceStyle      // PM advice style (果断激进 | 审慎稳健 | 数据驱动)
) {
    public record RiskProfile(int maxPositionPct, int maxDrawdownPct, int stopLossTolerancePct) {}
    public record TimeProfile(String defaultHorizon, int swingTimeoutDays) {}

    // ═══════════════════════════════════════════════════════════════
    // Predefined profiles
    // ═══════════════════════════════════════════════════════════════

    /** 趋势动量 — 短线游资风格，追强汰弱，量价为主 */
    public static final InvestStyleProfile MOMENTUM = new InvestStyleProfile(
        "momentum", "趋势动量", "炒股养家 / 鑫多多 / Askiing",
        "顺势而为，强者恒强。市场的方向就是你的方向。不预测，只跟随。"
            + "量价关系比基本面更能告诉你资金在想什么。"
            + "止损是交易的成本，不是错误。",
        "优先关注: 资金流向 > 技术面 > 情绪面 > 催化事件 > 新闻."
            + "基本面权重降低。重点关注量价异动和游资席位。",
        Map.of(AnalystMarket.ROLE, 1.3, AnalystHotMoney.ROLE, 1.5, AnalystSentiment.ROLE, 1.2,
            AnalystFundamentals.ROLE, 0.5, AnalystNews.ROLE, 0.8, AnalystPolicy.ROLE, 0.7, AnalystLockup.ROLE, 0.6),
        new RiskProfile(30, 10, 8),
        new TimeProfile("短期(1天-2周)", 14),
        "果断激进"
    );

    /** 价值逆向 — 芒格/李录风格，长持有，安全边际第一 */
    public static final InvestStyleProfile VALUE = new InvestStyleProfile(
        "value", "价值逆向", "查理·芒格 / 李录 / 段永平",
        "用合理的价格买入伟大的公司，然后什么都不做。"
            + "在别人恐惧时贪婪，但只在自己的能力圈内贪婪。"
            + "安全边际是第一原则。宁愿错过，不愿做错。"
            + "伟大的生意不需要每天都关注股价。",
        "优先关注: 基本面质量 > 假设可靠性 > 政策面 > 解禁风险."
            + "短期技术面和资金流向是噪音。关注护城河、管理层质量和现金流。",
        Map.of(AnalystFundamentals.ROLE, 1.5, AnalystPolicy.ROLE, 1.2, AnalystLockup.ROLE, 1.3,
            AnalystMarket.ROLE, 0.6, AnalystHotMoney.ROLE, 0.3, AnalystSentiment.ROLE, 0.7, AnalystNews.ROLE, 0.8),
        new RiskProfile(15, 20, 20),
        new TimeProfile("中长期(6个月-3年)", 180),
        "审慎稳健"
    );

    /** 成长 GARP — Peter Lynch 风格，合理价格买成长 */
    public static final InvestStyleProfile GARP = new InvestStyleProfile(
        "garp", "成长GARP", "彼得·林奇",
        "寻找 PEG < 1 的成长股——用合理的价格买成长。\n"
            + "核心指标 PEG = 市盈率(PE) ÷ 净利润复合增速(G)。\n"
            + "- PEG ≤ 0.5: 极度低估，可能是价值陷阱或市场误判\n"
            + "- PEG 0.5~1.0: 典型GARP标的，估值匹配增长，高性价比\n"
            + "- PEG 1.0~1.5: 合理偏贵，需催化事件支撑\n"
            + "- PEG > 1.5: 估值透支成长，泡沫风险大，回避\n"
            + "- PEG < 0.3 且增速很低(<5%): 属于价值股，不是GARP\n"
            + "了解你的公司比了解市场更重要。持有直到故事改变，而不是股价改变。",
        "优先关注: PEG指标 > 催化事件 > 基本面质量 > 行业前景."
            + "技术面用于择时。财务分析必须输出PEG计算。"  ,
        Map.of(AnalystFundamentals.ROLE, 1.3, AnalystNews.ROLE, 1.2, AnalystSentiment.ROLE, 1.1,
            AnalystPolicy.ROLE, 1.0, AnalystMarket.ROLE, 0.9, AnalystHotMoney.ROLE, 0.8, AnalystLockup.ROLE, 0.7),
        new RiskProfile(20, 15, 12),
        new TimeProfile("中期(1-12个月)", 90),
        "审慎稳健"
    );

    /** 量化对冲 — Simons 风格，纯概率，无观点 */
    public static final InvestStyleProfile QUANT = new InvestStyleProfile(
        "quant", "量化对冲", "詹姆斯·西蒙斯",
        "没有观点，只有概率。任何单一事件都是噪音，统计优势才是信号。"
            + "分散是唯一的免费午餐。永远不要让单笔交易决定生死。"
            + "纪律和仓位管理比预测方向更重要。",
        "优先关注: 技术面统计 > 资金流向模式 > 风险指标."
            + "避免叙事性分析。关注统计学显著性而非故事。",
        Map.of(AnalystMarket.ROLE, 1.4, AnalystHotMoney.ROLE, 1.3, AnalystFundamentals.ROLE, 0.9,
            AnalystSentiment.ROLE, 0.5, AnalystNews.ROLE, 0.5, AnalystPolicy.ROLE, 0.5, AnalystLockup.ROLE, 0.7),
        new RiskProfile(5, 5, 2),
        new TimeProfile("极短期(1-5天)", 5),
        "数据驱动"
    );

    /** All available profiles for selection. */
    public static final List<InvestStyleProfile> ALL = List.of(
        MOMENTUM, VALUE, GARP, QUANT
    );

    /** Lookup by id. Supports aliases: "trend" → momentum, "valueContrarian"/"value" → value, "growth" → garp. */
    public static InvestStyleProfile of(String id) {
        if (id == null || id.isBlank()) return VALUE;
        String normalized = switch (id.toLowerCase()) {
            case "trend", "momentum" -> "momentum";
            case "value", "valuecontrarian" -> "value";
            case "growth", "garp" -> "garp";
            case "quant", "quantitative" -> "quant";
            default -> id;
        };
        return ALL.stream().filter(p -> p.id().equalsIgnoreCase(normalized))
            .findFirst().orElse(VALUE);
    }

    /** Default (value). */
    public static InvestStyleProfile defaultProfile() { return VALUE; }

    /**
     * Search cache TTL in minutes — must survive at least one full diagnosis
     * (~5 min) plus a rerun. Shorter styles refresh sooner; longer styles
     * tolerate staleness since fundamentals/industry data ages slowly.
     */
    public int searchCacheTtlMinutes() {
        return switch (id) {
            case "momentum" -> 10;         // trend: one diagnosis + one rerun
            case "quant" -> 8;             // quant: one light diagnosis + rerun
            case "garp" -> 20;             // growth: several reruns
            case "value" -> 30;            // value: fundamentals stable intraday
            default -> 10;
        };
    }

    /** Format the profile as context text for LLM ingestion. */
    public String toContext() {
        var sb = new StringBuilder();
        sb.append("=== 投资风格 ===\n");
        sb.append("流派: ").append(label()).append("\n");
        sb.append("核心理念: ").append(coreBelief()).append("\n");
        sb.append("决策框架: ").append(decisionFrame()).append("\n");
        sb.append("风险偏好: 单票上限").append(risk().maxPositionPct()).append("% ")
            .append("最大回撤").append(risk().maxDrawdownPct()).append("% ")
            .append("止损容差").append(risk().stopLossTolerancePct()).append("%\n");
        sb.append("持仓周期: ").append(time().defaultHorizon()).append("\n");
        sb.append("决策风格: ").append(adviceStyle()).append("\n");

        sb.append("分析维度权重: ");
        analystWeights().forEach((k, v) ->
            sb.append(k).append("=").append(String.format("%.1f", v)).append(" "));
        sb.append("\n");
        return sb.toString();
    }
}
