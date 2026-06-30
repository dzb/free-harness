package com.jujin.agent.analysis.analyst;

import com.jujin.agent.analysis.KEY;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.NodeOutput;
import com.jujin.agent.analysis.debate.BullBearDebate;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Extracts and evaluates all implicit assumptions from analyst reports.
 *
 * <p>Runs after the 7 analysts but before the Manager synthesizes. For each
 * assumption, it rates reliability (high/medium/low) and identifies which
 * assumptions are most critical — if they're wrong, the whole thesis collapses.
 *
 */
public final class AssumptionExtractor {

    private static final Logger LOG = LoggerFactory.getLogger(AssumptionExtractor.class);
    private final LlmClient fastLlm;

    public AssumptionExtractor(LlmClient fastLlm) {
        this.fastLlm = fastLlm;
    }

    public void extract(FlowContext ctx) {
        NodeEmitter emit = new NodeEmitter("assumptions", ctx);
        emit.start("");
        String code = ctx.getAs(KEY.CODE);
        LOG.info("Assumption extraction starting for {}", code);

        var input = new StringBuilder();
        input.append(BullBearDebate.buildAnalystReportContext(ctx));
        input.append("\n=== 投资论点 ===\n")
            .append(ctx.<String>getAs(KEY.THESIS) != null
                ? ctx.<String>getAs(KEY.THESIS) : "(未生成)");

        String fullInput = input.toString();
        JsonObject r = null;
        try {
            r = fastLlm.chatStructured(ASSUMPTION_PROMPT, fullInput);
        } catch (Exception e) {
            LOG.warn("Assumption extraction first attempt failed: {} — retrying with short prompt", e.getMessage());
            try {
                r = fastLlm.chatStructured(ASSUMPTION_SHORT_PROMPT, fullInput);
            } catch (Exception e2) {
                LOG.error("Assumption extraction retry also failed: {}", e2.getMessage(), e2);
            }
        }
        if (r != null) {
            String summaryVal = NodeEmitter.nv(r, "summary", "");
            String assumptionsVal = NodeEmitter.nv(r, "criticalAssumptions", "");
            String risksVal = NodeEmitter.nv(r, "keyRisks", "");
            String qualityVal = NodeEmitter.nv(r, "analysisQuality", "adequate");
            ctx.put(KEY.ASSUMPTIONS, assumptionsVal);
            ctx.put(KEY.ASSUMPTION_RISKS, risksVal);
            ctx.put(KEY.ASSUMPTION_QUALITY, qualityVal);
            NodeOutput.put(ctx, "assumptions", summaryVal, qualityVal);
            LOG.info("Assumption extraction done: summary={} assumptions={} risks={} quality={}",
                summaryVal.length(), assumptionsVal.length(), risksVal.length(), qualityVal);
            emit.done();
        } else {
            ctx.put(KEY.ASSUMPTIONS, "");
            NodeOutput.put(ctx, "assumptions", "[假设提取] 失败", "neutral");
            emit.error("both attempts failed");
        }
    }

    /** Build assumption context for injection into Manager / PM context. */
    public static String buildContext(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, "assumptions");
        String assumptions = ctx.<String>getAs(KEY.ASSUMPTIONS);
        String risks = ctx.<String>getAs(KEY.ASSUMPTION_RISKS);

        if ((summary == null || summary.isBlank())
            && (assumptions == null || assumptions.isBlank())
            && (risks == null || risks.isBlank())) return "";

        var sb = new StringBuilder();
        sb.append("=== 关键假设评估 ===\n");
        if (summary != null && !summary.isBlank()) sb.append(summary).append("\n\n");
        if (assumptions != null && !assumptions.isBlank())
            sb.append("关键假设:\n").append(assumptions).append("\n");
        if (risks != null && !risks.isBlank())
            sb.append("假设风险:\n").append(risks).append("\n");
        return sb.toString();
    }

    /** Shorter fallback prompt — less demanding, higher success rate. */
    private static final String ASSUMPTION_SHORT_PROMPT = """
        Review the analyst reports below. Identify the 2-3 most critical
        implicit assumptions. For each: state the assumption, which report
        makes it, and rate reliability (high/medium/low). Write a 2-sentence
        summary in Chinese.

        Output JSON:
        {"summary":"<2 sentences in Chinese>","criticalAssumptions":[
          {"assumption":"<statement>","source":"<analyst>","reliability":"high|medium|low","impactIfWrong":"critical|significant|minor","howToVerify":"<>"}
        ],"keyRisks":["<>"],"analysisQuality":"rigorous|adequate|superficial"}
        """;

    private static final String ASSUMPTION_PROMPT = """
        You are a critical thinking coach. Review the 7 analyst reports and
        investment thesis below. Your job is to identify and evaluate ALL
        IMPLICIT ASSUMPTIONS that the analysts are making — things they take
        for granted without proof.

        For each assumption:
        1. State it explicitly — what exactly is being assumed?
        2. Which analyst(s) are making this assumption?
        3. Rate its reliability: HIGH (widely accepted, data-backed),
           MEDIUM (plausible but debatable), LOW (speculative, wishful thinking)
        4. If this assumption is wrong, how badly does it damage the thesis?
           (CRITICAL | SIGNIFICANT | MINOR)

        Also identify:
        - The 2-3 most critical assumptions the PM should verify
        - Any assumptions that contradict each other across reports
        - What key data points would validate or invalidate each critical assumption

        Output as JSON:
        {
          "summary": "<2-3 sentence overall assessment of analysis quality from an assumption perspective, in Chinese>",
          "criticalAssumptions": [
            {
              "assumption": "<statement>",
              "source": "<which analyst/report>",
              "reliability": "high|medium|low",
              "impactIfWrong": "critical|significant|minor",
              "howToVerify": "<what data would prove or disprove this?>"
            }
          ],
          "contradictions": ["<assumption A from report X contradicts assumption B from report Y>", ...],
          "keyRisks": ["<risk if critical assumptions are wrong>", ...],
          "analysisQuality": "rigorous|adequate|superficial"
        }
        """;
}
