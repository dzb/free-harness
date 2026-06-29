package com.jujin.agent.analysis.debate;

import com.jujin.agent.analysis.*;
import com.jujin.agent.analysis.analyst.NodeEmitter;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

public final class BullBearDebate {

    private static final Logger LOG = LoggerFactory.getLogger(BullBearDebate.class);
    private static final List<AnalystRegistry.Entry> ANALYSTS = AnalystRegistry.ALL;

    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;
    private final int rounds;

    public BullBearDebate(LlmClient fastLlm, DiagnosisMemory memory, int rounds) {
        this.fastLlm = fastLlm;
        this.memory = memory;
        this.rounds = rounds;
    }

    public boolean runDebateRound(String side, int round, FlowContext ctx) {
        if (round > 0 && consensusReached(ctx, round)) {
            LOG.info("Debate consensus reached at R{}, skipping {}/R{}", round - 1, side, round);
            return false;
        }
        if (side.equals("bull")) bullRound(round, ctx);
        else bearRound(round, ctx);
        return true;
    }

    private static boolean consensusReached(FlowContext ctx, int round) {
        String prevBullSent = ctx.<String>getAs(DiagnosisKeys.debateSentiment("bull", round - 1));
        String prevBearSent = ctx.<String>getAs(DiagnosisKeys.debateSentiment("bear", round - 1));
        if (prevBullSent == null || prevBearSent == null) return false;
        return prevBullSent.equals(prevBearSent);
    }

    private void bullRound(int round, FlowContext ctx) { doRound("bull", round, ctx, true); }
    private void bearRound(int round, FlowContext ctx) { doRound("bear", round, ctx, false); }

    private void doRound(String side, int round, FlowContext ctx, boolean isFirstSpeaker) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        String nodeKey = side + round;
        NodeEmitter emit = new NodeEmitter(nodeKey, ctx);
        String stance = side.equals("bull") ? "bullish" : "bearish";
        emit.start("");
        LOG.info("Debate {} R{} starting for {}", side, round + 1, code);

        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, side);
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        var ctx2 = new StringBuilder(memCtx).append(buildAnalystReportContext(ctx))
            .append("\n=== 投资论点 ===\n").append(ctx.<String>getAs(DiagnosisKeys.THESIS))
            .append("\n\n--- 辩论历史 ---\n");

        for (int pr = 0; pr < round; pr++) {
            String pb = ctx.<String>getAs(DiagnosisKeys.debateArgument("bull", pr));
            String pe = ctx.<String>getAs(DiagnosisKeys.debateArgument("bear", pr));
            if (pb != null) ctx2.append("\n第").append(pr + 1).append("轮多方: ").append(pb).append("\n");
            if (pe != null) ctx2.append("第").append(pr + 1).append("轮空方: ").append(pe).append("\n");
        }
        if (round > 0)
            ctx2.append("\n⚠️ 第").append(round + 1)
                .append("轮：深入挖掘新视角，不要重复之前观点。逐点回应对方上一轮论点。\n");

        if (!isFirstSpeaker) {
            String thisBull = ctx.<String>getAs(DiagnosisKeys.debateArgument("bull", round));
            ctx2.append("\n本轮多方观点: ").append(thisBull != null ? thisBull : "暂无").append("\n");
        }

        JsonObject r = null;
        try {
            r = fastLlm.chatStructured(debatePrompt(market, stance), ctx2.toString());
        } catch (Exception e) {
            LOG.error("{} debate R{} failed: {}", side, round + 1, e.getMessage());
        }

        if (r != null) {
            ctx.put(DiagnosisKeys.debateArgument(side, round), NodeEmitter.nv(r, "argument", side + "辩论结果"));
            ctx.put(DiagnosisKeys.debateSentiment(side, round), stance);
            ctx.put(DiagnosisKeys.debateSummary(side, round), NodeEmitter.nv(r, "argument", ""));
            ctx.put(DiagnosisKeys.debateConviction(side, round), NodeEmitter.nv(r, "conviction", "medium"));
            LOG.info("{} debate R{} done for {} ({} ms)", side, round + 1, code, System.currentTimeMillis() - t0);
            emit.done();
        } else {
            ctx.put(DiagnosisKeys.debateArgument(side, round), side + "辩论失败");
            ctx.put(DiagnosisKeys.debateSentiment(side, round), "neutral");
            emit.error(side + " debate failed");
        }
    }

    public static String buildAnalystReportContext(FlowContext ctx) {
        var sb = new StringBuilder();
        String qGate = ctx.<String>getOrDefault(DiagnosisKeys.DATA_QUALITY_SUMMARY, "");
        if (!qGate.isBlank())
            sb.append("=== 数据质量评估 (低质量报告需降权使用) ===\n").append(qGate).append("\n\n");
        sb.append("=== 7份原始分析师报告 ===\n");
        for (var a : ANALYSTS) {
            sb.append("### ").append(a.label()).append("分析师 ###\n");
            sb.append(ctx.<String>getOrDefault(DiagnosisKeys.analystSummary(a.role()), "无")).append("\n\n");
        }
        return sb.toString();
    }

    private static String debatePrompt(Market m, String stance) {
        String label = MarketLabels.marketLabel(m);
        String opposite = stance.equals("bullish") ? "bearish" : "bullish";
        return "You are a " + stance + " researcher for " + label
            + ". Review the investment thesis and debate history below.\n\n"
            + "Your job:\n"
            + "1. ARGUE from the " + stance + " perspective with specific evidence\n"
            + "2. STRESS-TEST the " + opposite + " case: what extreme scenario would destroy it?\n"
            + "3. Estimate the probability of that extreme scenario (1-100%)\n\n"
            + "Output as JSON: {\"role\":\"" + stance + "\",\"argument\":\"<argument in Chinese>\","
            + "\"conviction\":\"high|medium|low\",\"keyEvidence\":[\"e1\",\"e2\"],"
            + "\"extremeScenario\":\"<worst case for " + opposite + " thesis>\","
            + "\"extremeProbability\":<1-100>}";
    }
}
