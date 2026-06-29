package com.jujin.agent.analysis.analyst;

import com.jujin.agent.analysis.DiagnosisKeys;
import com.jujin.agent.analysis.LlmClient;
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
 * <p>Uses {@code deepLlm} because assumption analysis requires multi-step reasoning.
 */
public final class AssumptionExtractor {

    private static final Logger LOG = LoggerFactory.getLogger(AssumptionExtractor.class);
    private final LlmClient deepLlm;

    public AssumptionExtractor(LlmClient deepLlm) {
        this.deepLlm = deepLlm;
    }

    public void extract(FlowContext ctx) {
        NodeEmitter emit = new NodeEmitter("assumptions", ctx);
        emit.start("");
        String code = ctx.getAs(DiagnosisKeys.CODE);
        LOG.info("Assumption extraction starting for {}", code);

        var input = new StringBuilder();
        input.append(BullBearDebate.buildAnalystReportContext(ctx));
        input.append("\n=== 投资论点 ===\n")
            .append(ctx.<String>getAs(DiagnosisKeys.THESIS) != null
                ? ctx.<String>getAs(DiagnosisKeys.THESIS) : "(未生成)");

        try {
            JsonObject r = deepLlm.chatStructured(ASSUMPTION_PROMPT, input.toString());
            ctx.put(DiagnosisKeys.ASSUMPTIONS, NodeEmitter.nv(r, "criticalAssumptions", ""));
            ctx.put(DiagnosisKeys.ASSUMPTION_RISKS, NodeEmitter.nv(r, "keyRisks", ""));
            ctx.put(DiagnosisKeys.ASSUMPTION_QUALITY, NodeEmitter.nv(r, "analysisQuality", "adequate"));
            ctx.put(DiagnosisKeys.ASSUMPTION_SUMMARY, NodeEmitter.nv(r, "summary", ""));
            LOG.info("Assumption extraction done: quality={}",
                NodeEmitter.nv(r, "analysisQuality", "adequate"));
            emit.done();
        } catch (Exception e) {
            LOG.error("Assumption extraction failed: {}", e.getMessage());
            ctx.put(DiagnosisKeys.ASSUMPTIONS, "");
            ctx.put(DiagnosisKeys.ASSUMPTION_SUMMARY, "[假设提取] 失败");
            emit.error(e.getMessage());
        }
    }

    /** Build assumption context for injection into Manager / PM context. */
    public static String buildContext(FlowContext ctx) {
        String summary = ctx.<String>getAs(DiagnosisKeys.ASSUMPTION_SUMMARY);
        if (summary == null || summary.isBlank()) return "";

        var sb = new StringBuilder();
        sb.append("=== 关键假设评估 ===\n");
        sb.append(summary).append("\n\n");

        String assumptions = ctx.<String>getAs(DiagnosisKeys.ASSUMPTIONS);
        if (assumptions != null && !assumptions.isBlank())
            sb.append("关键假设:\n").append(assumptions).append("\n");

        String risks = ctx.<String>getAs(DiagnosisKeys.ASSUMPTION_RISKS);
        if (risks != null && !risks.isBlank())
            sb.append("假设风险:\n").append(risks).append("\n");

        return sb.toString();
    }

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
