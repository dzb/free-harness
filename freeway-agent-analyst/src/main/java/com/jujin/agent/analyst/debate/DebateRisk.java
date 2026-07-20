package com.jujin.agent.analyst.debate;

import com.jujin.agent.analyst.DiagnosisMemory;
import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.analyst.MarketLabels;
import com.jujin.agent.analyst.NodeOutput;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;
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
    private final DiagnosisMemory memory;
    private final int rounds;

    @Inject
    public DebateRisk(LlmClient fastLlm, DiagnosisMemory memory,
                      @Value("${DIAGNOSIS_RISK_ROUNDS:2}") int rounds) {
        this.fastLlm = fastLlm;
        this.memory = memory;
        this.rounds = rounds;
    }

    /** Run one side (aggressive / conservative / neutral) of one risk debate round. */
    public void runRound(String stance, int round, FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);
        String dagNode = "risk_" + switch (stance) {
                case "aggressive" -> "agg";
                case "conservative" -> "con";
                default -> "neu";
            } + "_" + round;

        // Per-role memory for this risk stance
        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(
                code,
                "risk-" + stance
            );
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        LOG.info("Risk debate {} R{} starting for {}", stance, round + 1, code);

        var input = new StringBuilder();
        String riskMetrics = ctx.<String>getOrDefault(
            KEY.VOLATILITY_METRICS,
            ""
        );
        if (!riskMetrics.isBlank()) input
            .append("=== 风险量化指标 ===\n")
            .append(riskMetrics)
            .append("\n\n");
        input
            .append("投资计划:\n")
            .append(ctx.<String>getOrDefault(KEY.INVESTMENT_PLAN, ""))
            .append("\n\n");
        input
            .append("交易方案:\n")
            .append(ctx.<String>getOrDefault(KEY.TRADER_PLAN, ""))
            .append("\n\n");
        input.append(DebateBullBear.buildAnalystReportContext(ctx));
        input.append("\n--- 风险辩论历史 ---\n");
        for (int r = 0; r < rounds; r++) {
            String prevAgg = ctx.<String>getAs(
                KEY.risk_argument("aggressive", r)
            );
            String prevCon = ctx.<String>getAs(
                KEY.risk_argument("conservative", r)
            );
            String prevNeu = ctx.<String>getAs(
                KEY.risk_argument("neutral", r)
            );
            if (r < round || (r == round && !stance.equals("aggressive"))) {
                if (prevAgg != null) input
                    .append("激进 R")
                    .append(r + 1)
                    .append(": ")
                    .append(prevAgg)
                    .append("\n");
                if (prevCon != null) input
                    .append("保守 R")
                    .append(r + 1)
                    .append(": ")
                    .append(prevCon)
                    .append("\n");
                if (prevNeu != null) input
                    .append("中性 R")
                    .append(r + 1)
                    .append(": ")
                    .append(prevNeu)
                    .append("\n");
            }
        }
        if (round > 0) input
            .append("\n⚠️ 第")
            .append(round + 1)
            .append("轮风险辩论，请基于前几轮深化分析。");

        JsonObject r = null;
        try {
            r = fastLlm.chatStructured(
                riskPrompt(stance, market),
                input.toString()
            );
        } catch (Exception e) {
            LOG.error(
                "Risk debate {} R{} failed: {}",
                stance,
                round + 1,
                e.getMessage(),
                e
            );
        }

        if (r != null) {
            String arg = NodeOutput.nv(r, KEY.LLM_RISK_ARGUMENT, "");
            String sentiment = stance.equals("aggressive")
                ? "bullish"
                : stance.equals("conservative")
                  ? "bearish"
                  : "neutral";
            ctx.put(KEY.risk_argument(stance, round), arg);
            ctx.put(KEY.risk_position(stance, round),
                NodeOutput.nv(r, KEY.LLM_RISK_POSITION, ""));
            ctx.put(KEY.risk_confidence(stance, round),
                NodeOutput.nv(r, KEY.LLM_RISK_CONFIDENCE, "medium"));
            ctx.put(KEY.risk_sentiment(stance, round), sentiment);
            ctx.put(KEY.risk_summary(stance, round), arg);
            NodeOutput.put(ctx, dagNode, arg, sentiment);
            LOG.info(
                "Risk debate {} R{} done for {} ({} ms)",
                stance,
                round + 1,
                code,
                System.currentTimeMillis() - t0
            );
        } else {
            ctx.put(KEY.risk_argument(stance, round),
                stance + "风险分析R" + round + "失败"
            );
            NodeOutput.put(ctx, dagNode, stance + "风险分析失败", "neutral");
            ctx.put(KEY.error(dagNode), "Risk debate failed");
        }
    }

    private static String riskPrompt(String stance, Market m) {
        String label = MarketLabels.marketLabel(m);
        return switch (stance) {
            case "aggressive" -> """
            You are an aggressive risk-taker. Review the trading plan below.
            Argue for a MORE AGGRESSIVE approach -- larger position, earlier entry,
            wider stop loss to avoid being shaken out. Focus on upside potential
            and asymmetric reward opportunities.

            Output as JSON: {"role":"aggressive","llm_risk_argument":"<argument in Chinese>",
            "llm_risk_position":"<higher %%>","keyEvidence":["e1","e2"],
            "llm_risk_confidence":"high|medium|low"}
            """;
            case "conservative" -> """
            You are a conservative risk manager. Review the trading plan below.
            Argue for a MORE CAUTIOUS approach -- smaller position, later entry
            (after confirmation), tighter stop loss. Focus on capital preservation
            and downside protection.

            Output as JSON: {"role":"conservative","llm_risk_argument":"<argument in Chinese>",
            "llm_risk_position":"<lower %%>","keyEvidence":["e1","e2"],
            "llm_risk_confidence":"high|medium|low"}
            """;
            default -> """
            You are a balanced risk analyst for %s. Review the trading plan below.
            Argue for a NEUTRAL approach -- moderate position, standard entry,
            balanced stop loss. Weigh both upside and downside equally.

            Output as JSON: {"role":"neutral","llm_risk_argument":"<argument in Chinese>",
            "llm_risk_position":"<moderate %%>","keyEvidence":["e1","e2"],
            "llm_risk_confidence":"high|medium|low"}
            """.formatted(label);
        };
    }
}
