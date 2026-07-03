package com.jujin.agent.analysis.debate;

import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.KEY;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.MarketLabels;
import com.jujin.agent.analysis.NodeOutput;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Neutral debate referee — runs once after all bull-bear rounds complete.
 * Reviews the full debate transcript and produces a structured assessment of
 * argument quality, areas of agreement, blind spots, and a recommended net tilt.
 *
 * <p>Uses {@code deepLlm} because synthesis requires deeper reasoning than
 * fast adversarial generation.
 */
public final class NeutralDebate {

    private static final Logger LOG = LoggerFactory.getLogger(
        NeutralDebate.class
    );

    private final LlmClient deepLlm;
    private final DiagnosisMemory memory;

    public NeutralDebate(LlmClient deepLlm, DiagnosisMemory memory) {
        this.deepLlm = deepLlm;
        this.memory = memory;
    }

    /**
     * Evaluate the full bull-bear debate and produce a neutral assessment.
     *
     * @param ctx          flow context with all debate rounds already stored
     * @param debateRounds how many bull/bear rounds were run
     */
    public void evaluate(FlowContext ctx, int debateRounds) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);

        LOG.info("Neutral debate referee starting for {}", code);

        // Per-role memory for the neutral stance
        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, "neutral");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        // Build context: analyst reports + thesis + FULL debate (all rounds, uncompressed)
        var input = new StringBuilder(memCtx);
        input.append(BullBearDebate.buildAnalystReportContext(ctx));
        input
            .append("\n=== 投资论点 ===\n")
            .append(ctx.<String>getAs(KEY.THESIS))
            .append("\n\n");
        input.append("=== 多空辩论全文 ===\n");

        for (int r = 0; r < debateRounds; r++) {
            String bullArg = ctx.<String>getAs("bull-" + r + "-argument");
            String bearArg = ctx.<String>getAs("bear-" + r + "-argument");
            String bullConv = ctx.<String>getAs("bull-" + r + "-conviction");
            String bearConv = ctx.<String>getAs("bear-" + r + "-conviction");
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
            ctx.put(
                KEY.NEUTRAL_DEBATE_NET_TILT,
                NodeOutput.nv(r, "netTilt", "neutral")
            );
            ctx.put(
                KEY.NEUTRAL_DEBATE_STRONGER_SIDE,
                NodeOutput.nv(r, "strongerSide", "tie")
            );
            ctx.put(
                KEY.NEUTRAL_DEBATE_AGREEMENT,
                NodeOutput.nv(r, "areasOfAgreement", "")
            );
            ctx.put(
                KEY.NEUTRAL_DEBATE_DISAGREEMENT,
                NodeOutput.nv(r, "coreDisagreement", "")
            );
            ctx.put(
                KEY.NEUTRAL_DEBATE_BULL_STRONGEST,
                NodeOutput.nv(r, "bullStrongestPoint", "")
            );
            ctx.put(
                KEY.NEUTRAL_DEBATE_BEAR_STRONGEST,
                NodeOutput.nv(r, "bearStrongestPoint", "")
            );
            ctx.put(
                KEY.NEUTRAL_DEBATE_BLIND_SPOTS,
                NodeOutput.nv(r, "blindSpots", "")
            );
            ctx.put(
                KEY.NEUTRAL_DEBATE_ADVICE,
                NodeOutput.nv(r, "adviceForPM", "")
            );
            ctx.put(
                KEY.NEUTRAL_DEBATE_CONFIDENCE,
                NodeOutput.nv(r, "confidenceInAssessment", "medium")
            );

            // Build compact summary for SSE and PM
            String netTilt = NodeOutput.nv(r, "netTilt", "neutral");
            String advice = NodeOutput.nv(r, "adviceForPM", "");
            String summary =
                "[中立方评估] 净倾向: " + netTilt + " | 建议: " + advice;
            NodeOutput.put(ctx, "neutral_debate", summary, netTilt);

            LOG.info(
                "Neutral debate done for {}: netTilt={} strongerSide={} ({} ms)",
                code,
                netTilt,
                NodeOutput.nv(r, "strongerSide", "tie"),
                System.currentTimeMillis() - t0
            );
        } else {
            ctx.put(KEY.NEUTRAL_DEBATE_NET_TILT, "neutral");
            NodeOutput.put(
                ctx,
                "neutral_debate",
                "[中立方评估] 评估失败",
                "neutral"
            );
            ctx.put("neutral_debate_error", "Neutral debate failed");
        }
    }

    /**
     * Build the neutral-debate assessment text for injection into Plan / PM context.
     * Returns empty string if no neutral assessment was run.
     */
    public static String buildContext(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, "neutral_debate");
        if (summary == null || summary.isBlank()) return "";

        var sb = new StringBuilder();
        sb.append("=== 中立方辩论裁判评估 ===\n");

        String netTilt = ctx.<String>getAs(KEY.NEUTRAL_DEBATE_NET_TILT);
        if (netTilt != null) sb.append("净倾向: ").append(netTilt).append("\n");

        String stronger = ctx.<String>getAs(KEY.NEUTRAL_DEBATE_STRONGER_SIDE);
        if (stronger != null) sb.append("论据更强方: ")
            .append(stronger)
            .append("\n");

        String agreement = ctx.<String>getAs(KEY.NEUTRAL_DEBATE_AGREEMENT);
        if (agreement != null && !agreement.isBlank()) sb.append("双方共识: ")
            .append(agreement)
            .append("\n");

        String disagreement = ctx.<String>getAs(
            KEY.NEUTRAL_DEBATE_DISAGREEMENT
        );
        if (disagreement != null && !disagreement.isBlank()) sb.append(
            "核心分歧: "
        )
            .append(disagreement)
            .append("\n");

        String bullBest = ctx.<String>getAs(KEY.NEUTRAL_DEBATE_BULL_STRONGEST);
        if (bullBest != null && !bullBest.isBlank()) sb.append("牛方最强论据: ")
            .append(bullBest)
            .append("\n");

        String bearBest = ctx.<String>getAs(KEY.NEUTRAL_DEBATE_BEAR_STRONGEST);
        if (bearBest != null && !bearBest.isBlank()) sb.append("空方最强论据: ")
            .append(bearBest)
            .append("\n");

        String blind = ctx.<String>getAs(KEY.NEUTRAL_DEBATE_BLIND_SPOTS);
        if (blind != null && !blind.isBlank()) sb.append("盲点: ")
            .append(blind)
            .append("\n");

        String advice = ctx.<String>getAs(KEY.NEUTRAL_DEBATE_ADVICE);
        if (advice != null && !advice.isBlank()) sb.append("给PM的建议: ")
            .append(advice)
            .append("\n");

        String conf = ctx.<String>getAs(KEY.NEUTRAL_DEBATE_CONFIDENCE);
        if (conf != null) sb.append("评估置信度: ").append(conf).append("\n");

        return sb.toString();
    }

    private static String neutralPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a neutral debate referee for %s. You have read ALL rounds of
        the bull-bear debate above. Your job is NOT to debate or pick a side —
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
          "netTilt": "bullish|slightlyBullish|neutral|slightlyBearish|bearish",
          "strongerSide": "bull|bear|tie",
          "areasOfAgreement": ["双方都认为...", ...],
          "coreDisagreement": "<事实分歧 or 解读分歧, explain briefly>",
          "bullStrongestPoint": "<牛方最强论据, one sentence>",
          "bearStrongestPoint": "<空方最强论据, one sentence>",
          "blindSpots": ["双方都未考虑的...", ...],
          "confidenceInAssessment": "high|medium|low",
          "adviceForPM": "<一句话给投资经理的建议 in Chinese>"
        }
        """.formatted(label);
    }
}
