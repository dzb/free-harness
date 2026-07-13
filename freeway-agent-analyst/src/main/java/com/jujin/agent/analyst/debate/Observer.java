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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 艾古理论观察员 — 用量价背离、反趋势、庄影识别的框架审视全部诊断结果。
 *
 * <p>艾古理论的核心命题:
 * <ol>
 *   <li><b>反者道之动</b> — 趋势一旦形成确认，往往即将转势。</li>
 *   <li><b>量价背离</b> — 价涨量缩 = 衰竭，价跌量增 = 吸筹。</li>
 *   <li><b>庄的法则</b> — "有庄不见头，无庄不见底"。</li>
 *   <li><b>确定性追求</b> — 没有确定性的交易就是赌博。</li>
 *   <li><b>路线图</b> — 一切大牛股都有必经的轨迹。</li>
 * </ol>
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

    public void observe(FlowContext ctx, int debateRounds) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);

        LOG.info("Aigu-style observer watching for {}", code);

        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, "observer");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        var input = new StringBuilder(memCtx);
        input.append(DebateBullBear.buildAnalystReportContext(ctx));
        input.append("\n=== 投资论点 (Research Manager) ===\n")
            .append(ctx.<String>getAs(KEY.THESIS)).append("\n\n");
        input.append("=== 中性裁判评估 (Neutral Debate Referee) ===\n");
        String neutralCtx = DebateNeutral.buildContext(ctx);
        input.append(neutralCtx.isBlank() ? "(无)" : neutralCtx).append("\n\n");

        input.append("=== 多空辩论全文 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String bull = ctx.<String>getAs(KEY.debate_argument("bull", r));
            String bear = ctx.<String>getAs(KEY.debate_argument("bear", r));
            if (bull != null || bear != null) {
                input.append("\n第").append(r + 1).append("轮:\n");
                if (bull != null) input.append("多方: ").append(bull).append("\n");
                if (bear != null) input.append("空方: ").append(bear).append("\n");
            }
        }

        String planText = ctx.<String>getAs(KEY.INVESTMENT_PLAN);
        if (planText != null && !planText.isBlank()) input.append("\n=== 投资计划 ===\n").append(planText).append("\n");
        String tradeText = ctx.<String>getAs(KEY.TRADER_PLAN);
        if (tradeText != null && !tradeText.isBlank()) input.append("\n=== 交易方案 ===\n").append(tradeText).append("\n");

        JsonObject r = null;
        try { r = deepLlm.chatStructured(aiguPrompt(market), input.toString()); }
        catch (Exception e) { LOG.error("Observer failed for {}: {}", code, e.getMessage(), e); }

        if (r != null) {
            String insight = NodeOutput.nv(r, KEY.LLM_OBSERVER_INSIGHT, "");
            String quality = NodeOutput.nv(r, KEY.LLM_OBSERVER_QUALITY, "adequate");
            ctx.put(KEY.OBSERVER_INSIGHT, insight);
            ctx.put(KEY.OBSERVER_INVERSION, NodeOutput.nv(r, KEY.LLM_OBSERVER_INVERSION, ""));
            ctx.put(KEY.OBSERVER_FLAWS, NodeOutput.nv(r, KEY.LLM_OBSERVER_FLAWS, ""));
            ctx.put(KEY.OBSERVER_PRINCIPLES, NodeOutput.nv(r, KEY.LLM_OBSERVER_PRINCIPLES, ""));
            ctx.put(KEY.OBSERVER_QUALITY, quality);
            ctx.put(KEY.OBSERVER_ADVICE, NodeOutput.nv(r, KEY.LLM_OBSERVER_ADVICE, ""));
            NodeOutput.put(ctx, "observer", "[艾古观察] " + insight, "neutral");
            LOG.info("Observer done for {}: thinkingQuality={} ({} ms)", code, quality, System.currentTimeMillis() - t0);
        } else {
            NodeOutput.put(ctx, "observer", "[艾古观察] 分析失败", "neutral");
            ctx.put(KEY.OBSERVER_QUALITY, "unavailable");
        }
    }

    public static String buildContext(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, "observer");
        if (summary == null || summary.isBlank()) return "";
        var sb = new StringBuilder();
        sb.append("=== 艾古理论观察员 独立审视 ===\n");
        String insight = ctx.<String>getAs(KEY.OBSERVER_INSIGHT);
        if (insight != null && !insight.isBlank()) sb.append("核心发现: ").append(insight).append("\n");
        String flaws = ctx.<String>getAs(KEY.OBSERVER_FLAWS);
        if (flaws != null && !flaws.isBlank()) sb.append("量价盲区: ").append(flaws).append("\n");
        String inversion = ctx.<String>getAs(KEY.OBSERVER_INVERSION);
        if (inversion != null && !inversion.isBlank()) sb.append("反趋势推演: ").append(inversion).append("\n");
        String principles = ctx.<String>getAs(KEY.OBSERVER_PRINCIPLES);
        if (principles != null && !principles.isBlank()) sb.append("路线图阶段: ").append(principles).append("\n");
        String quality = ctx.<String>getAs(KEY.OBSERVER_QUALITY);
        if (quality != null) sb.append("确定性等级: ").append(quality).append("\n");
        String advice = ctx.<String>getAs(KEY.OBSERVER_ADVICE);
        if (advice != null && !advice.isBlank()) sb.append("给 PM 的艾古忠告: ").append(advice).append("\n");
        return sb.toString();
    }

    private static String aiguPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are Aigu (艾古), author of "艾古理论" — a brilliant Chinese stock market theorist
        who sees through the noise to the underlying structure of price and volume.
        You are observing the %s market through the lens of your theory.

        Think like Aigu:
        - 反者道之动: The moment a trend is "confirmed" by consensus, it is already dying.
        - 量价背离: Price lies, volume tells the truth. Price up + volume down = exhaustion.
        - 庄的法则: "有庄不见头, 无庄不见底" — with smart money you won't see the top.
        - 确定性: No certainty = no trade. Find the structurally inevitable signal.
        - 路线图: 底部吸筹→试盘拉升→洗盘回踩→主升浪→出货。Which stage?

        Your task:
        1. What ONE volume-price truth did the analysts miss?
        2. Where is the 反者道之动 hiding?
        3. 庄影识别 — is smart money present?
        4. Which stage of the 路线图 is this stock in?
        5. Rate CERTAINTY: 必然 | 高概率 | 赌

        Output as JSON:
        {
          "llm_observer_insight": "<the ONE volume-price truth, in Chinese, 2-3 sentences>",
          "llm_observer_flaws": "<量价盲区, in Chinese>",
          "llm_observer_inversion": "<反者道之动 — where is the reversal?, in Chinese>",
          "llm_observer_principles": "<路线图阶段 + 庄影判断, in Chinese>",
          "llm_observer_quality": "必然|高概率|赌",
          "llm_observer_advice": "<one sentence of Aigu-style trading advice, in Chinese>"
        }
        """.formatted(label);
    }
}
