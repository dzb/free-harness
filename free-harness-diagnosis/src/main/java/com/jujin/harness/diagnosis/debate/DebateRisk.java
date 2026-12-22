package com.jujin.harness.diagnosis.debate;

import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.prompt.MarketLabels;
import com.jujin.harness.diagnosis.prompt.PromptUtils;
import com.jujin.harness.diagnosis.prompt.StyleDirectives;
import com.jujin.harness.market.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Three-way risk debate (aggressive / conservative / neutral) over the investment plan.
 *
 * <p>Each perspective independently argues its risk stance, receiving the full
 * trading plan, analyst reports, and prior round history.
 */
public final class DebateRisk {

    private static final Logger LOG = LoggerFactory.getLogger(DebateRisk.class);

    private final LlmClient fastLlm;
    /** Round count is fixed by the graph; {@link PipelineContract} mirrors it. */
    private final int rounds = PipelineContract.RISK_ROUNDS;

    @Inject
    public DebateRisk(LlmClient fastLlm) {
        this.fastLlm = fastLlm;
    }

    /**
     * Run one risk-debate round: a SINGLE call produces all three stances.
     *
     * <p>Previously each stance was its own call (2 rounds × 3 stances = 6 calls per
     * diagnosis, ~15% of total LLM spend). Batching the stances into one call cuts
     * that to 1 call per round while keeping the same debate content — the model is
     * instructed to argue each stance independently, and the per-stance context keys
     * are written exactly as before so every downstream consumer is unaffected.
     */
    public void runAllStances(int round, FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        String dagNode = PipelineContract.riskRoundNodeId(round);

        var input = new StringBuilder();
        String riskMetrics = ctx.<String>getOrDefault(DiagnosisKeys.VOLATILITY_METRICS, "");
        if (!riskMetrics.isBlank())
            input.append("=== 风险量化指标 ===\n").append(riskMetrics).append("\n\n");
        input.append("投资计划:\n").append(ctx.<String>getOrDefault(DiagnosisKeys.INVESTMENT_PLAN, "")).append("\n\n");
        input.append("交易方案:\n").append(ctx.<String>getOrDefault(DiagnosisKeys.TRADER_PLAN, "")).append("\n\n");
        input.append(DebateBullBear.buildAnalystDigest(ctx));

        // Prior rounds, condensed except the most recent one.
        if (round > 0) {
            input.append("\n--- 前一轮风险辩论 ---\n");
            int r = round - 1;
            for (String stance : STANCES) {
                String prev = ctx.<String>getAs(DiagnosisKeys.risk_argument(stance, r));
                if (prev != null) input.append(stanceLabel(stance)).append(": ")
                    .append(condense(prev, true)).append("\n");
            }
            input.append("\n⚠️ 第").append(round + 1).append("轮: 针对上一轮的分歧深化, 不要重复。");
        }

        JsonObject r = null;
        try {
            r = fastLlm.chatStructured(allStancesPrompt(market, style(ctx), round), input.toString());
        } catch (Exception e) {
            LOG.error("Risk debate R{} failed for {}: {}", round + 1, code, e.getMessage(), e);
        }

        if (r != null) {
            var parts = new StringBuilder();
            for (String stance : STANCES) {
                // getObject 对"键存在但非对象"抛异常会炸掉整次诊断（AGENTS 自订规范:
                // 先 get 再 instanceof）— 模型把 stance 输出成字符串/数组是现实畸形态
                Object raw = r.get(stance);
                JsonObject s = raw instanceof JsonObject o ? o : null;
                String arg = s != null ? NodeOutput.nv(s, DiagnosisKeys.LLM_RISK_ARGUMENT, "") : "";
                String pos = s != null ? NodeOutput.nv(s, DiagnosisKeys.LLM_RISK_POSITION, "") : "";
                String stop = s != null ? NodeOutput.nv(s, DiagnosisKeys.LLM_RISK_STOP, "") : "";
                String conf = s != null ? NodeOutput.nv(s, DiagnosisKeys.LLM_RISK_CONFIDENCE, "medium") : "medium";
                ctx.put(DiagnosisKeys.risk_argument(stance, round), arg);
                ctx.put(DiagnosisKeys.risk_position(stance, round), pos);
                ctx.put(DiagnosisKeys.risk_stop(stance, round), stop);
                ctx.put(DiagnosisKeys.risk_confidence(stance, round), conf);
                if (!arg.isBlank())
                    parts.append(stanceLabel(stance)).append("(仓位").append(pos.isBlank() ? "?" : pos)
                         .append("%): ").append(PromptUtils.clip(arg, 120)).append("\n");
            }
            NodeOutput.put(ctx, dagNode, parts.toString().strip(), "neutral");
            LOG.info("Risk debate R{} done for {} ({} ms)", round + 1, code,
                System.currentTimeMillis() - t0);
        } else {
            // Write every contract key on the failure path too — the completeness gate
            // measures pipeline structure, not LLM availability.
            for (String stance : STANCES) {
                ctx.put(DiagnosisKeys.risk_argument(stance, round), stanceLabel(stance) + "风险分析R" + round + "失败");
                ctx.put(DiagnosisKeys.risk_position(stance, round), "");
                ctx.put(DiagnosisKeys.risk_stop(stance, round), "");
                ctx.put(DiagnosisKeys.risk_confidence(stance, round), "low");
            }
            ctx.put(DiagnosisKeys.error(dagNode), "risk debate round " + (round + 1) + " failed");
            NodeOutput.put(ctx, dagNode, "风险辩论 R" + (round + 1) + " 失败", "neutral");
        }
    }

    private static final String[] STANCES = {"aggressive", "conservative", "neutral"};

    private static String stanceLabel(String stance) {
        return switch (stance) {
            case "aggressive" -> "激进";
            case "conservative" -> "保守";
            default -> "中性";
        };
    }

    private static String style(FlowContext ctx) {
        return ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_ID, "value");
    }

    /** Prior-round text: full for the most recent round, condensed otherwise. */
    private static String condense(String text, boolean recent) {
        return recent ? text
            : com.jujin.harness.diagnosis.prompt.PromptUtils.clip(text, 160);
    }

    /**
     * One call, three stances. The model must argue each stance from its own premise
     * and must NOT average them into a single view — the value to the PM is the
     * spread between the three positions, not a blended opinion.
     */
    private static String allStancesPrompt(Market m, String style, int round) {
        String label = MarketLabels.marketLabel(m);
        String lens = """
            当前流派: """ + StyleDirectives.identity(style) + """
            严格遵守该流派的约束 (见用户消息首段的投资哲学): 单票上限、止损容差、持仓周期
            都必须与之一致。三方建议的仓位都不得突破单票上限。
            """;
        String discipline = """
            三方必须给出**彼此不同**的判断, 体现真实分歧, 不要折中成同一个数字。
            每方只答 4 项, 论证 ≤120 字:
            - 建议仓位百分比 (纯数字)
            - 止损价 (或距入场价的百分比)
            - 按该仓位与止损计算的最大亏损百分比
            - 什么可观测事件出现则说明这一方错了
            禁止模糊措辞 (可能/或将/不排除), 用"若 X 则 Y"且 X 可观测。
            """;
        // NOTE: the format args apply to the WHOLE concatenation, so every literal
        // percent sign in the JSON template must be escaped as %% — a bare "%>" or
        // "%%" mismatch throws at runtime (caught by the live run, not by compile).
        return ("""
            You are running a three-way risk review of a %s trading plan, round %d.
            Argue the SAME plan from three independent risk appetites:

            - aggressive: larger position, earlier entry, wider stop; focus on upside and
              asymmetric reward. Must NOT exceed the philosophy's 单票上限.
            - conservative: smaller position, later entry, tighter stop; focus on capital
              preservation and downside.
            - neutral: moderate sizing; judge which of the other two has the better
              risk-adjusted case rather than splitting the difference.

            """ + lens + discipline + """
            Output ONLY this compact JSON (three keys, no extra fields, no markdown fences):
            {"aggressive":{"llm_risk_argument":"<中文, ≤120字, 含数字>","llm_risk_position":"<仓位%%, 纯数字>","llm_risk_stop":"<止损价或%%>","llm_risk_confidence":"high|medium|low","llm_falsifier":"<证伪条件>"},
             "conservative":{"llm_risk_argument":"<中文, ≤120字, 含数字>","llm_risk_position":"<仓位%%, 纯数字>","llm_risk_stop":"<止损价或%%>","llm_risk_confidence":"high|medium|low","llm_falsifier":"<证伪条件>"},
             "neutral":{"llm_risk_argument":"<中文, ≤120字, 含数字>","llm_risk_position":"<仓位%%, 纯数字>","llm_risk_stop":"<止损价或%%>","llm_risk_confidence":"high|medium|low","llm_falsifier":"<证伪条件>"}}
            """).formatted(label, round + 1)
            + "\n" + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity();
    }
}
