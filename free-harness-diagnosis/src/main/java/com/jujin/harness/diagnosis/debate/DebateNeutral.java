package com.jujin.harness.diagnosis.debate;
import com.jujin.harness.diagnosis.role.RoleCatalog;


import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.prompt.MarketLabels;
import com.jujin.harness.market.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Neutral debate referee — runs once after all bull_bear rounds complete.
 * Reviews the full debate transcript and produces a structured assessment of
 * argument quality, areas of agreement, blind spots, and a recommended net tilt.
 *
 * <p>Uses {@code deepLlm} because synthesis requires deeper reasoning than
 * fast adversarial generation.
 */
public final class DebateNeutral {

    private static final Logger LOG = LoggerFactory.getLogger(
        DebateNeutral.class
    );

    private final LlmClient deepLlm;
    private final DiagnosisMemory memory;

    @Inject
    public DebateNeutral(@Inject("deep") LlmClient deepLlm, DiagnosisMemory memory) {
        this.deepLlm = deepLlm;
        this.memory = memory;
    }

    /**
     * Evaluate the full bull_bear debate and produce a neutral assessment.
     *
     * @param ctx          flow context with all debate rounds already stored
     * @param debateRounds how many bull/bear rounds were run
     */
    public void evaluate(FlowContext ctx, int debateRounds) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);

        LOG.info("Neutral debate referee starting for {}", code);

        // Per-role memory for the neutral stance
        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, "neutral");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        // Build context: analyst reports + thesis + FULL debate (all rounds, uncompressed)
        var input = new StringBuilder(memCtx);
        input.append(DebateBullBear.buildAnalystDigest(ctx));
        input
            .append("\n=== 投资论点 ===\n")
            .append(com.jujin.harness.diagnosis.dag.NodeOutput.thesisDigest(ctx))
            .append("\n\n");
        input.append("=== 多空辩论全文 ===\n");

        for (int r = 0; r < debateRounds; r++) {
            String bullArg = ctx.<String>getAs(DiagnosisKeys.debate_argument("bull", r));
            String bearArg = ctx.<String>getAs(DiagnosisKeys.debate_argument("bear", r));
            String bullConv = ctx.<String>getAs(DiagnosisKeys.debate_conviction("bull", r));
            String bearConv = ctx.<String>getAs(DiagnosisKeys.debate_conviction("bear", r));
            input
                .append("\n第")
                .append(r + 1)
                .append("轮:\n");
            input
                .append("多方(conviction=")
                .append(bullConv != null ? bullConv : "?")
                .append("): ")
                .append(bullArg != null ? bullArg : "(无)")
                .append("\n");
            input
                .append("空方(conviction=")
                .append(bearConv != null ? bearConv : "?")
                .append("): ")
                .append(bearArg != null ? bearArg : "(无)")
                .append("\n");
        }

        JsonObject r = null;
        try {
            r = deepLlm.chatStructured(neutralPrompt(market), input.toString());
        } catch (Exception e) {
            LOG.error(
                "Neutral debate failed for {}: {}",
                code,
                e.getMessage(),
                e
            );
        }

        if (r != null) {
            ctx.put(DiagnosisKeys.NEUTRAL_NET_TILT, com.jujin.harness.diagnosis.dag.Sentiments
                .canonical(NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_NET_TILT, "neutral")));
            ctx.put(DiagnosisKeys.NEUTRAL_STRONGER_SIDE, NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_STRONGER_SIDE, "tie"));
            ctx.put(DiagnosisKeys.NEUTRAL_AGREEMENT, NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_AGREEMENT, ""));
            ctx.put(DiagnosisKeys.NEUTRAL_DISAGREEMENT, NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_DISAGREEMENT, ""));
            ctx.put(DiagnosisKeys.NEUTRAL_BULL_STRONGEST, NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_BULL_STRONGEST, ""));
            ctx.put(DiagnosisKeys.NEUTRAL_BEAR_STRONGEST, NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_BEAR_STRONGEST, ""));
            ctx.put(DiagnosisKeys.NEUTRAL_BLIND_SPOTS, NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_BLIND_SPOTS, ""));
            ctx.put(DiagnosisKeys.NEUTRAL_ADVICE, NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_ADVICE, ""));
            ctx.put(DiagnosisKeys.NEUTRAL_CONFIDENCE, NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_CONFIDENCE, "medium"));

            // Build compact summary for SSE and PM
            String netTilt = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_NET_TILT);
            String advice = NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_ADVICE, "");
            String summary =
                "[中立方评估] 净倾向: " + netTilt + " | 建议: " + advice;
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.NODE_NEUTRAL_DEBATE, summary, netTilt);

            LOG.info(
                "Neutral debate done for {}: netTilt={} strongerSide={} ({} ms)",
                code,
                netTilt,
                NodeOutput.nv(r, DiagnosisKeys.LLM_NEUTRAL_STRONGER_SIDE, "tie"),
                System.currentTimeMillis() - t0
            );
        } else {
            // 失败路径补齐全部契约键（与成功路径同形，与 DebateBullBear/DebateRisk 约定一致）—
            // 否则一次 deepLlm 抖动把完整性百分比砸穿，把可用性故障误报成结构性缺损（审计 1.2）。
            ctx.put(DiagnosisKeys.NEUTRAL_NET_TILT, "neutral");
            ctx.put(DiagnosisKeys.NEUTRAL_STRONGER_SIDE, "tie");
            ctx.put(DiagnosisKeys.NEUTRAL_AGREEMENT, "");
            ctx.put(DiagnosisKeys.NEUTRAL_DISAGREEMENT, "");
            ctx.put(DiagnosisKeys.NEUTRAL_BULL_STRONGEST, "");
            ctx.put(DiagnosisKeys.NEUTRAL_BEAR_STRONGEST, "");
            ctx.put(DiagnosisKeys.NEUTRAL_BLIND_SPOTS, "");
            ctx.put(DiagnosisKeys.NEUTRAL_ADVICE, "");
            ctx.put(DiagnosisKeys.NEUTRAL_CONFIDENCE, "low");
            NodeOutput.put(
                ctx,
                "neutral_debate",
                "[中立方评估] 评估失败",
                "neutral"
            );
            ctx.put(DiagnosisKeys.ERROR_NEUTRAL_DEBATE, "Neutral debate failed");
        }
    }

    /**
     * Build the neutral-debate assessment text for injection into Plan / PM context.
     * Returns empty string if no neutral assessment was run.
     */
    public static String buildContext(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.NODE_NEUTRAL_DEBATE);
        if (summary == null || summary.isBlank()) return "";

        var sb = new StringBuilder();
        sb.append("=== 中立方辩论裁判评估 ===\n");

        String netTilt = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_NET_TILT);
        if (netTilt != null) sb.append("净倾向: ").append(netTilt).append("\n");

        String stronger = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_STRONGER_SIDE);
        if (stronger != null) sb.append("论据更强方: ")
            .append(stronger)
            .append("\n");

        String agreement = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_AGREEMENT);
        if (agreement != null && !agreement.isBlank()) sb.append("双方共识: ")
            .append(agreement)
            .append("\n");

        String disagreement = ctx.<String>getAs(
            DiagnosisKeys.NEUTRAL_DISAGREEMENT
        );
        if (disagreement != null && !disagreement.isBlank()) sb.append(
            "核心分歧: "
        )
            .append(disagreement)
            .append("\n");

        String bullBest = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_BULL_STRONGEST);
        if (bullBest != null && !bullBest.isBlank()) sb.append("牛方最强论据: ")
            .append(bullBest)
            .append("\n");

        String bearBest = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_BEAR_STRONGEST);
        if (bearBest != null && !bearBest.isBlank()) sb.append("空方最强论据: ")
            .append(bearBest)
            .append("\n");

        String blind = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_BLIND_SPOTS);
        if (blind != null && !blind.isBlank()) sb.append("盲点: ")
            .append(blind)
            .append("\n");

        String advice = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_ADVICE);
        if (advice != null && !advice.isBlank()) sb.append("给PM的建议: ")
            .append(advice)
            .append("\n");

        String conf = ctx.<String>getAs(DiagnosisKeys.NEUTRAL_CONFIDENCE);
        if (conf != null) sb.append("评估置信度: ").append(conf).append("\n");

        return sb.toString();
    }

    private static String neutralPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You have read ALL rounds of
        the bull_bear debate above. Your job is NOT to debate or pick a side —
        it is to OBJECTIVELY EVALUATE the quality of arguments from both sides.

        Assess:
        1. Which side provided stronger, more specific evidence (not just rhetoric)?
        2. What key facts do both sides agree on (explicitly or implicitly)?
        3. What is the CORE disagreement — a factual dispute or an interpretation dispute?
        4. Are there important blind spots neither side addressed?
        5. What is your recommended "net tilt" for the portfolio manager?

        Be specific. Reference actual arguments from the debate. Don't be wishy-washy —
        if one side clearly has better evidence, say so. If both have merit, explain why.

        Output as JSON:
        {
          "llm_neutral_net_tilt": "bullish|slightlyBullish|neutral|slightlyBearish|bearish",
          "llm_neutral_stronger_side": "bull|bear|tie",
          "llm_neutral_agreement": ["双方都认为...", ...],
          "llm_neutral_disagreement": "<事实分歧 or 解读分歧, explain briefly>",
          "llm_neutral_bull_strongest": "<牛方最强论据, one sentence>",
          "llm_neutral_bear_strongest": "<空方最强论据, one sentence>",
          "llm_neutral_blind_spots": ["双方都未考虑的...", ...],
          "llm_neutral_confidence": "high|medium|low",
          "llm_neutral_advice": "<一句话给投资经理的建议 in Chinese>"
        }
        """.formatted(label) + "\n" + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity();
    }
}
