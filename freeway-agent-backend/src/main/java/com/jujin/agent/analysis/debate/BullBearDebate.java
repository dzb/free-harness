package com.jujin.agent.analysis.debate;

import com.jujin.agent.analysis.*;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BullBearDebate {

    private static final Logger LOG = LoggerFactory.getLogger(
        BullBearDebate.class
    );
    private static final List<AnalystRegistry.Entry> ANALYSTS =
        AnalystRegistry.ALL;

    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;
    private final int rounds;

    @Inject
    public BullBearDebate(
        LlmClient fastLlm,
        DiagnosisMemory memory,
        @Value("${DIAGNOSIS_DEBATE_ROUNDS:3}") int rounds
    ) {
        this.fastLlm = fastLlm;
        this.memory = memory;
        this.rounds = rounds;
    }

    public boolean runDebateRound(String side, int round, FlowContext ctx) {
        if (round > 0 && consensusReached(ctx, round)) {
            LOG.info(
                "Debate consensus reached at R{}, skipping {}/R{}",
                round - 1,
                side,
                round
            );
            return false;
        }
        if (side.equals("bull")) bullRound(round, ctx);
        else bearRound(round, ctx);
        return true;
    }

    private static boolean consensusReached(FlowContext ctx, int round) {
        String prevBullSent = ctx.<String>getAs(
            KEY.debate_sentiment("bull", round - 1)
        );
        String prevBearSent = ctx.<String>getAs(
            KEY.debate_sentiment("bear", round - 1)
        );
        if (prevBullSent == null || prevBearSent == null) return false;
        return prevBullSent.equals(prevBearSent);
    }

    private void bullRound(int round, FlowContext ctx) {
        doRound("bull", round, ctx, true);
    }

    private void bearRound(int round, FlowContext ctx) {
        doRound("bear", round, ctx, false);
    }

    private void doRound(
        String side,
        int round,
        FlowContext ctx,
        boolean isFirstSpeaker
    ) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);
        String nodeKey = side + "-" + round;

        String stance = side.equals("bull") ? "bullish" : "bearish";

        LOG.info("Debate {} R{} starting for {}", side, round + 1, code);

        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, side);
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        var ctx2 = new StringBuilder(memCtx)
            .append(buildAnalystReportContext(ctx))
            .append("\n=== 投资论点 ===\n")
            .append(ctx.<String>getAs(KEY.THESIS))
            .append("\n\n--- 辩论历史 ---\n");

        for (int pr = 0; pr < round; pr++) {
            String pb = ctx.<String>getAs(KEY.debate_argument("bull", pr));
            String pe = ctx.<String>getAs(KEY.debate_argument("bear", pr));
            if (pb != null) ctx2.append("\n第")
                .append(pr + 1)
                .append("轮多方: ")
                .append(pb)
                .append("\n");
            if (pe != null) ctx2.append("第")
                .append(pr + 1)
                .append("轮空方: ")
                .append(pe)
                .append("\n");
        }
        if (round > 0) ctx2.append("\n⚠️ 第")
            .append(round + 1)
            .append(
                "轮：深入挖掘新视角，不要重复之前观点。逐点回应对方上一轮论点。\n"
            );

        if (!isFirstSpeaker) {
            String thisBull = ctx.<String>getAs(KEY.debate_argument("bull", round));
            ctx2.append("\n本轮多方观点: ")
                .append(thisBull != null ? thisBull : "暂无")
                .append("\n");
        }

        JsonObject r = null;
        try {
            r = fastLlm.chatStructured(
                debatePrompt(market, stance),
                ctx2.toString()
            );
        } catch (Exception e) {
            LOG.error(
                "{} debate R{} failed: {}",
                side,
                round + 1,
                e.getMessage(),
                e
            );
        }

        if (r != null) {
            ctx.put(
                KEY.debate_argument(side, round),
                NodeOutput.nv(r, KEY.LLM_DEBATE_ARGUMENT, side + "辩论结果")
            );
            ctx.put(KEY.debate_sentiment(side, round), stance);
            ctx.put(
                KEY.debate_summary(side, round),
                NodeOutput.nv(r, KEY.LLM_DEBATE_ARGUMENT, "")
            );
            ctx.put(
                KEY.debate_conviction(side, round),
                NodeOutput.nv(r, KEY.LLM_DEBATE_CONVICTION, "medium")
            );
            ctx.put(
                KEY.debate_confidence(side, round),
                NodeOutput.nv(r, KEY.LLM_DEBATE_CONFIDENCE, "medium")
            );
            NodeOutput.put(
                ctx,
                nodeKey,
                NodeOutput.nv(r, KEY.LLM_DEBATE_ARGUMENT, side + "辩论结果"),
                stance
            );
            LOG.info(
                "{} debate R{} done for {} ({} ms)",
                side,
                round + 1,
                code,
                System.currentTimeMillis() - t0
            );
        } else {
            ctx.put(side + "-" + round + "-argument", side + "辩论失败");
            ctx.put(side + "-" + round + "-sentiment", "neutral");
            NodeOutput.put(ctx, nodeKey, side + "辩论失败", "neutral");
            ctx.put(nodeKey + "_error", side + " debate failed");
        }
    }

    public static String buildAnalystReportContext(FlowContext ctx) {
        var sb = new StringBuilder();
        String qGate = ctx.<String>getOrDefault(KEY.QUALITY_SUMMARY, "");
        if (!qGate.isBlank()) sb.append(
            "=== 数据质量评估 (低质量报告需降权使用) ===\n"
        )
            .append(qGate)
            .append("\n\n");
        sb.append("=== 7份原始分析师报告 ===\n");
        for (var a : ANALYSTS) {
            sb.append("### ").append(a.label()).append("分析师 ###\n");
            String report = NodeOutput.output(ctx, a.role());
            sb.append(report != null ? report : "无").append("\n\n");
        }
        return sb.toString();
    }

    private static String debatePrompt(Market m, String stance) {
        String label = MarketLabels.marketLabel(m);
        String opposite = stance.equals("bullish") ? "bearish" : "bullish";
        return (
            "You are a " +
            stance +
            " researcher for " +
            label +
            ". Review the investment thesis and debate history below.\n\n" +
            "Your job:\n" +
            "1. ARGUE from the " +
            stance +
            " perspective with specific evidence\n" +
            "2. STRESS-TEST the " +
            opposite +
            " case: what extreme scenario would destroy it?\n" +
            "3. Estimate the probability of that extreme scenario (1-100%)\n\n" +
            "Output as JSON: {\"role\":\"" +
            stance +
            "\",\"llm_debate_argument\":\"<argument in Chinese>\"," +
            "\"llm_debate_conviction\":\"high|medium|low\"," +
            "\"llm_debate_confidence\":\"high|medium|low\",\"keyEvidence\":[\"e1\",\"e2\"]," +
            "\"extremeScenario\":\"<worst case for " +
            opposite +
            " thesis>\"," +
            "\"extremeProbability\":<1-100>}"
        );
    }
}
