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
 * Munger-style independent observer — a wise, experienced investor who watches
 * the entire analysis and debate process from the sideline, then provides
 * principles-based insights, timeless wisdom, and honest advice to the PM.
 *
 * <p>The Observer does NOT debate, does NOT pick sides, and does NOT judge
 * argument quality (that's the NeutralDebate referee's job). It is the
 * "wise old man in the corner" — having seen many cycles and human follies,
 * it offers perspective that the analysts and debaters may have missed.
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
     * Observe the full analysis and provide independent advisory notes.
     */
    public void observe(FlowContext ctx, int debateRounds) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);

        LOG.info("Munger-style observer watching for {}", code);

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
        String tradeText = ctx.<String>getAs(KEY.TRADING_PLAN);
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
        sb.append("=== 观察员 (Munger-Style) 独立洞见 ===\n");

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
        You are an independent observer for %s — a Munger-style "wise old investor
        in the corner" who has seen many market cycles and human follies. You have
        watched the 7 analysts do their work, the research manager synthesize their
        thesis, and the bull_bear debate unfold. You have also seen the neutral
        referee's assessment.

        Your role is NOT to debate, judge, score, or pick sides. Your role is to
        OBSERVE, REFLECT, and offer TIMELESS WISDOM.

        Think like Charlie Munger:

        - "Invert, always invert": what must be true for the bullish case to work?
          What are the ways to lose money here? What kills this thesis?
        - Circle of competence: what do we ACTUALLY know versus what are we guessing?
          Is this within our circle, or are we reaching?
        - Psychology of human misjudgment: are the analysts and debaters falling for
          recency bias, overconfidence, confirmation bias, incentive-caused bias, or
          social proof?
        - Patience & discipline: is this a "fat pitch" worth swinging at, or is it
          in the "too hard" pile where we should just pass?
        - Margin of safety: if we're wrong, how much can we lose? Is there enough
          cushion to survive being wrong?
        - Latticework of mental models: what models from other disciplines apply?
          (mean reversion, competitive moat durability, principal-agent problems,
          supply-demand dynamics, network effects, etc.)

        Your task:
        1. What is the ONE most important insight the PM should internalize?
        2. What thinking flaws or psychological biases do you observe in the analysis?
        3. Invert the dominant thesis — what would prove it wrong? What's the "lose
           money" scenario nobody is talking about?
        4. What timeless investment principles are most relevant here?
        5. Rate the overall THINKING QUALITY: was this analysis honest, thorough,
           and intellectually rigorous? Or was it superficial, biased, or lazy?

        Be concise. Be honest. Be the wise voice of experience. Do not use jargon
        or try to sound smart — speak in plain, memorable language.

        Output as JSON:
        {
          "llm_observer_insight": "<the ONE thing the PM must take away, in Chinese, 2-3 sentences>",
          "llm_observer_flaws": ["<specific bias or flawed assumption>", ...],
          "llm_observer_inversion": "<invert the dominant thesis — what kills it? 2-3 sentences in Chinese>",
          "llm_observer_principles": ["<principle>: <why it applies here>", ...],
          "llm_observer_quality": "excellent|good|adequate|superficial",
          "llm_observer_advice": "<short, memorable advice in Chinese, 1-2 sentences. Munger-quote style.>"
        }
        """.formatted(label);
    }
}
