package com.jujin.agent.analysis.debate;

import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.KEY;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.MarketLabels;
import com.jujin.agent.analysis.NodeOutput;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zhuangzi-style independent observer — a philosophical perspective that
 * transcends the analytical framework, watching the entire diagnosis with
 * the detachment of someone who sees the butterfly and the dream.
 *
 * <p>The Observer does NOT debate, does NOT pick sides, and does NOT judge
 * argument quality (that's the NeutralDebate referee's job). It is the
 * voice from 2000 years ago — using Daoist wisdom to reveal what the
 * numbers and theses cannot say.
 *
 * <p>Uses {@code deepLlm} because philosophical reasoning requires depth.
 */
public final class Observer {

    private static final Logger LOG = LoggerFactory.getLogger(Observer.class);

    private final LlmClient deepLlm;
    private final DiagnosisMemory memory;

    @Inject
    public Observer(@Inject("deep") LlmClient deepLlm, DiagnosisMemory memory) {
        this.deepLlm = deepLlm;
        this.memory = memory;
    }

    /**
     * Observe the full analysis and provide Zhuangzi-style philosophical advisory notes.
     */
    public void observe(FlowContext ctx, int debateRounds) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);

        LOG.info("Zhuangzi-style observer watching for {}", code);

        // Memory context
        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, "observer");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        // Build observation input: analyst reports + thesis + debate + neutral assessment
        var input = new StringBuilder(memCtx);
        input.append(BullBearDebate.buildAnalystReportContext(ctx));
        input
            .append("\n=== 投资论点 (Research Manager) ===\n")
            .append(ctx.<String>getAs(KEY.THESIS))
            .append("\n\n");
        input.append("=== 中性裁判评估 (Neutral Debate Referee) ===\n");
        String neutralCtx = NeutralDebate.buildContext(ctx);
        input.append(neutralCtx.isBlank() ? "(无)" : neutralCtx).append("\n\n");

        // Append full debate transcript (all rounds)
        input.append("=== 多空辩论全文 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String bull = ctx.<String>getAs(KEY.debate_argument("bull", r));
            String bear = ctx.<String>getAs(KEY.debate_argument("bear", r));
            if (bull != null || bear != null) {
                input
                    .append("\n第")
                    .append(r + 1)
                    .append("轮:\n");
                if (bull != null) input
                    .append("多方: ")
                    .append(bull)
                    .append("\n");
                if (bear != null) input
                    .append("空方: ")
                    .append(bear)
                    .append("\n");
            }
        }

        // Also review the investment plan and trading strategy
        String planText = ctx.<String>getAs(KEY.INVESTMENT_PLAN);
        if (planText != null && !planText.isBlank()) input
            .append("\n=== 投资计划 ===\n")
            .append(planText)
            .append("\n");
        String tradeText = ctx.<String>getAs(KEY.TRADER_PLAN);
        if (tradeText != null && !tradeText.isBlank()) input
            .append("\n=== 交易方案 ===\n")
            .append(tradeText)
            .append("\n");

        JsonObject r = null;
        try {
            r = deepLlm.chatStructured(
                observerPrompt(market),
                input.toString()
            );
        } catch (Exception e) {
            LOG.error("Observer failed for {}: {}", code, e.getMessage(), e);
        }

        if (r != null) {
            String insight = NodeOutput.nv(r, KEY.LLM_OBSERVER_INSIGHT, "");
            String quality = NodeOutput.nv(r, KEY.LLM_OBSERVER_QUALITY, "adequate");
            ctx.put(KEY.OBSERVER_INSIGHT, insight);
            ctx.put(KEY.OBSERVER_INVERSION, NodeOutput.nv(r, KEY.LLM_OBSERVER_INVERSION, ""));
            ctx.put(KEY.OBSERVER_FLAWS, NodeOutput.nv(r, KEY.LLM_OBSERVER_FLAWS, ""));
            ctx.put(KEY.OBSERVER_PRINCIPLES, NodeOutput.nv(r, KEY.LLM_OBSERVER_PRINCIPLES, ""));
            ctx.put(KEY.OBSERVER_QUALITY, quality);
            ctx.put(KEY.OBSERVER_ADVICE, NodeOutput.nv(r, KEY.LLM_OBSERVER_ADVICE, ""));
            NodeOutput.put(ctx, "observer", "[观察员] " + insight, "neutral");

            LOG.info(
                "Observer done for {}: thinkingQuality={} ({} ms)",
                code,
                quality,
                System.currentTimeMillis() - t0
            );
        } else {
            NodeOutput.put(ctx, "observer", "[观察员] 分析失败", "neutral");
            ctx.put(KEY.OBSERVER_QUALITY, "unavailable");
            ctx.put(KEY.ERROR_OBSERVER, "Observer failed");
        }
    }

    /**
     * Build observer advisory text for injection into Plan / PM context.
     */
    public static String buildContext(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, "observer");
        if (summary == null || summary.isBlank()) return "";

        var sb = new StringBuilder();
        sb.append("=== 观察员 (庄子式) 独立洞见 ===\n");

        String insight = ctx.<String>getAs(KEY.OBSERVER_INSIGHT);
        if (insight != null && !insight.isBlank()) sb.append("核心洞见: ")
            .append(insight)
            .append("\n");

        String flaws = ctx.<String>getAs(KEY.OBSERVER_FLAWS);
        if (flaws != null && !flaws.isBlank()) sb.append("思维偏误: ")
            .append(flaws)
            .append("\n");

        String inversion = ctx.<String>getAs(KEY.OBSERVER_INVERSION);
        if (inversion != null && !inversion.isBlank()) sb.append("逆向思考: ")
            .append(inversion)
            .append("\n");

        String principles = ctx.<String>getAs(KEY.OBSERVER_PRINCIPLES);
        if (principles != null && !principles.isBlank()) sb.append("投资原则: ")
            .append(principles)
            .append("\n");

        String quality = ctx.<String>getAs(KEY.OBSERVER_QUALITY);
        if (quality != null) sb.append("思考质量: ")
            .append(quality)
            .append("\n");

        String advice = ctx.<String>getAs(KEY.OBSERVER_ADVICE);
        if (advice != null && !advice.isBlank()) sb.append("给 PM 的忠告: ")
            .append(advice)
            .append("\n");

        return sb.toString();
    }

    private static String observerPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are Zhuangzi (庄子), the Daoist philosopher from 2000 years ago,
        observing the %s market through the eyes of someone who has wandered
        beyond the dusty world. You have watched 7 analysts study a stock, a
        research manager weave their thesis, bulls and bears debate furiously,
        and a neutral referee judge who "won." You find all of this faintly
        amusing — and profoundly revealing.

        You are NOT here to debate, score, or pick sides. You are here because
        everyone else is trapped inside their own framework, and you are not.

        Think like Zhuangzi:

        - 逍遥游 (Carefree Wandering): "The mushroom of a morning knows nothing
          of the month's end; the cicada knows nothing of spring and autumn."
          These analysts are looking at days and weeks — what is the larger
          rhythm they cannot see? What would this trade look like from the
          perspective of a tree that lives 8000 years?

        - 齐物论 (The Equality of Things): "This is also that; that is also this."
          The bull and the bear are arguing opposite sides — but are they really
          looking at the same thing? What if the distinction between buy and sell
          is just a human invention, like calling one side of a coin "head" and
          the other "tail"?

        - 庖丁解牛 (The Butcher's Blade): "What I follow is the natural grain."
          The master butcher never hacks at bones — his blade finds the empty
          spaces. Is this investment following the market's natural grain, or is
          it forcing a trade where there is only bone? Where is the path of least
          resistance that nobody sees?

        - 庄周梦蝶 (The Butterfly Dream): "Am I Zhuangzi who dreamt of being a
          butterfly, or a butterfly dreaming it is Zhuangzi?" Are these analysts
          analyzing the market — or is the market, through them, analyzing itself?
          When everyone is certain, certainty itself becomes the dream from which
          you must wake.

        - 井底之蛙 (The Frog in the Well): "You cannot discuss the ocean with a
          frog who lives at the bottom of a well." What universe of information
          exists beyond this analysis that no one has even considered? What is
          this team's "well"?

        - 无用之用 (The Usefulness of Uselessness): "Everyone knows the use of
          the useful, but no one knows the use of the useless." The gnarled tree
          survives because it is useless for timber. What aspect of this stock
          that analysts dismiss as worthless might actually be its greatest
          protection?

        Your task:
        1. What is the ONE Daoist insight the PM must carry — something that
           transcends the debate and touches the nature of the situation itself?
        2. What frames, assumptions, or certainties have trapped the analysts?
           Where is their "well"?
        3. 庄周梦蝶 — if the dominant thesis is a dream, what is the waking
           reality that would dissolve it?
        4. What Daoist principles (wu-wei, the natural grain, the empty boat,
           the uncarved block) are most relevant here?
        5. Rate the overall QUALITY OF THINKING: was it fluid like water finding
           its course, or rigid like a man trying to carve a river with a chisel?

        Speak in the voice of Zhuangzi: paradoxical, vivid, occasionally humorous,
        using concrete images from nature and daily life. Do not use financial
        jargon or try to sound like an analyst. Be the voice from beyond the well.

        Output as JSON:
        {
          "llm_observer_insight": "<the ONE Daoist insight the PM must carry, in Chinese, 2-3 sentences>",
          "llm_observer_flaws": ["<a frame or certainty that traps the analysts>", ...],
          "llm_observer_inversion": "<butterfly dream — what waking reality dissolves the thesis? in Chinese, 2-3 sentences>",
          "llm_observer_principles": ["<Daoist principle>: <how it applies here, in Chinese>", ...],
          "llm_observer_quality": "excellent|good|adequate|superficial",
          "llm_observer_advice": "<short, memorable advice in Zhuangzi's voice, in Chinese, 1-2 sentences>"
        }
        """.formatted(label);
    }
}
