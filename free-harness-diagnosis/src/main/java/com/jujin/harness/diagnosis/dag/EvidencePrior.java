package com.jujin.harness.diagnosis.dag;
import com.jujin.harness.diagnosis.DiagnosisResult.Decision;

import com.jujin.harness.diagnosis.role.AnalystRegistry;
import com.jujin.freeway.flow.FlowContext;
import java.util.List;

/**
 * 系统证据先验（审计评估 G1/G5）— PM 决策的算术锚点。
 *
 * <p>PM 的心算负载是优柔的结构性根源：~14K 字符散文里给 7 份报告加权。聚合本身是
 * 确定性算术（权重×方向×置信），该由 Java 算完再交给 PM —— PM 的职能从"从头决断"
 * 变成"对先验下裁决"：同意，或点名先验哪一项inputs失真。与 G4 之前辩论提供的
 * "裁判锚点"同位，且辩论默认关闭后更成为唯一的对抗性校准源。
 *
 * <p>组成：
 * <ul>
 *   <li>方向净分：Σ(风格权重 × 情绪符号 × 置信/100) ÷ Σ权重 ∈ [-1,1]，附分档判读</li>
 *   <li>风险三方仓位带（round 0 的 aggressive/conservative/neutral 数字）</li>
 *   <li>计划算术 RR：(target − entry) ÷ (entry − stop)，entry 取区间中点 —
 *       不让模型做算术（G5）；模型枚举仅留作交叉核对</li>
 *   <li>裁判倾向（辩论开启时存在）</li>
 * </ul>
 */
public final class EvidencePrior {

    private EvidencePrior() {}

    /** ctx 槽：净分 Double（PM 决策分歧检查用）。 */
    public static final String NET_KEY = "prior_net_score";

    private static final double STRONG = 0.35;
    private static final double WEAK = 0.10;

    public static String build(FlowContext ctx) {
        var styleCtx = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_CTX, "");
        var rows = new StringBuilder();
        double weighted = 0, weightSum = 0;
        int counted = 0;

        for (var a : AnalystRegistry.ALL) {
            String sentiment = ctx.<String>getAs(DiagnosisKeys.sentiment(a.role()));
            if (sentiment == null || "暂不可用".equals(NodeOutput.output(ctx, a.role()))) continue;
            double w = AnalystRegistry.weightFor(a.role(), styleCtx);
            int conf = NodeOutput.confidence(ctx, a.role());
            double dir = switch (sentiment) {
                case "bullish" -> 1;
                case "bearish" -> -1;
                default -> 0;
            };
            weighted += w * dir * conf / 100.0;
            weightSum += w;
            counted++;
            rows.append("  ").append(a.label())
                .append(" [w=").append(String.format("%.1f", w))
                .append(" ").append(sentiment).append(" c=").append(conf).append("%]")
                .append(" → ").append(dir > 0 ? "+" : dir < 0 ? "−" : "0")
                .append(" ").append(String.format("%.2f", dir * conf / 100.0 * w)).append('\n');
        }
        if (counted == 0) return "";
        double net = weightSum > 0 ? weighted / weightSum : 0;
        ctx.put(NET_KEY, net);
        LOG.info("EvidencePrior {}: net={} {}", ctx.<String>getOrDefault(DiagnosisKeys.CODE, "?"),
            String.format("%+.2f", net), band(net));

        var sb = new StringBuilder("方向净分 ").append(String.format("%+.2f", net))
            .append(" ∈ [-1,+1]（").append(band(net)).append("）— 按 风格权重×情绪×自评置信 计算，")
            .append(counted).append(" 份报告参与\n").append(rows);

        // 风险三方仓位带
        var trio = riskBand(ctx);
        if (!trio.isBlank()) sb.append("风险席位仓位带: ").append(trio).append('\n');

        // 计划算术 RR
        var rr = arithmeticRR(ctx);
        if (rr != null) {
            sb.append("计划算术风险收益比: ").append(String.format("%.1fx", rr))
              .append("（由入场/止损/目标价计算，非模型自评）\n");
        }

        // 裁判（辩论开启时）
        var tilt = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_NET_TILT);
        var stronger = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_STRONGER_SIDE);
        if (tilt != null) {
            sb.append("中立裁判: 净倾向=").append(tilt)
              .append(stronger != null ? " 强方=" + stronger : "").append('\n');
        }

        sb.append("\n⚠ 你的决策若与净分方向相反, 必须在 llm_pm_dissent_ruling 点名先验哪个输入不可靠"
            + "（如某报告自评置信虚高/被质量门降为C/D）; 净分只是起点, 裁决权在你。");
        return sb.toString();
    }

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(EvidencePrior.class);

    /** PM 决策与先验的关系常开记录（对齐率是辩论关闭后的核心观测数据，不改判）。 */
    public static void checkDivergence(FlowContext ctx, String code, Decision decision) {
        Object v = ctx.get(NET_KEY);
        if (!(v instanceof Double net)) return;
        int dir = switch (decision) {
            case BUY, OVERWEIGHT -> 1;
            case SELL, UNDERWEIGHT -> -1;
            case HOLD -> 0;
        };
        if (dir != 0 && Math.abs(net) >= STRONG && dir * net < 0) {
            LOG.warn("PM {} decided {} against prior net {} — divergence (review dissent_ruling)",
                code, decision, String.format("%+.2f", net));
        } else if (dir == 0 && Math.abs(net) >= STRONG) {
            LOG.warn("PM {} chose HOLD while prior net {} is directional — check key_factor grounding",
                code, String.format("%+.2f", net));
        } else {
            LOG.info("PM {} = {} vs prior net {} (aligned={})", code, decision,
                String.format("%+.2f", net), dir == 0 || dir * net > 0);
        }
    }

    private static String band(double net) {
        double a = Math.abs(net);
        if (a < WEAK) return "无统计优势区, ±0.10 内";
        String strength = a >= STRONG ? "强" : "弱";
        return strength + (net > 0 ? "看多" : "看空") + "优势";
    }

    private static String riskBand(FlowContext ctx) {
        var parts = new java.util.ArrayList<String>();
        for (String stance : List.of("aggressive", "conservative", "neutral")) {
            String p = ctx.<String>getAs(DiagnosisKeys.risk_position(stance, 0));
            Double v = LlmNumberParser.parseDouble(p);
            if (v != null) parts.add(stance.charAt(0) + "=" + v.intValue() + "%");
        }
        return String.join("|", parts);
    }

    /** (target − entry) ÷ (entry − stop)，entry 取区间中点；参数序不成立时返回 null。 */
    public static Double arithmeticRR(FlowContext ctx) {
        var entries = LlmNumberParser.numbersIn(ctx.<String>getOrDefault(DiagnosisKeys.LLM_PLAN_ENTRY_RANGE, ""));
        Double stop = LlmNumberParser.parseDouble(ctx.<String>getOrDefault(DiagnosisKeys.LLM_PLAN_STOP_LOSS, ""));
        Double target = LlmNumberParser.parseDouble(ctx.<String>getOrDefault(DiagnosisKeys.LLM_PLAN_TARGET, ""));
        if (entries.isEmpty() || stop == null || target == null) return null;
        double entry = entries.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double risk = entry - stop;
        double reward = target - entry;
        if (risk <= 0 || reward <= 0) return null;
        return reward / risk;
    }
}
