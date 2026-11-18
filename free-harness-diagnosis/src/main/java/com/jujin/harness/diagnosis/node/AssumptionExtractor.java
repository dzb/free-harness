package com.jujin.harness.diagnosis.node;
import static com.jujin.harness.diagnosis.dag.NodeOutput.thesisDigest;



import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.debate.DebateBullBear;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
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

    @Inject
    public AssumptionExtractor(LlmClient fastLlm) {
        this.fastLlm = fastLlm;
    }

    public void extract(FlowContext ctx) {

        String code = ctx.getAs(DiagnosisKeys.CODE);
        LOG.info("Assumption extraction starting for {}", code);

        var input = new StringBuilder();
        input.append(DebateBullBear.buildAnalystDigest(ctx));
        // 论点（传输层）：假设提取要识别"论证暗含哪些前提"，需要比观察员更完整的论证
        // ——给 1200 字预算（摘要有余时用摘要，不足时从全文补）。
        input.append("\n=== 投资论点 ===\n")
            .append(thesisDigest(ctx, 1_200));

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
            String summaryVal = NodeOutput.nv(r, DiagnosisKeys.LLM_ASSUMPTION_SUMMARY, "");
            String assumptionsVal = NodeOutput.nv(r, DiagnosisKeys.LLM_CRITICAL_ASSUMPTIONS, "");
            String risksVal = NodeOutput.nv(r, DiagnosisKeys.LLM_ASSUMPTION_KEY_RISKS, "");
            String qualityVal = NodeOutput.nv(r, DiagnosisKeys.LLM_ASSUMPTION_QUALITY, "adequate");
            ctx.put(DiagnosisKeys.ASSUMPTIONS, assumptionsVal);
            ctx.put(DiagnosisKeys.ASSUMPTION_RISKS, risksVal);
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_ASSUMPTIONS, summaryVal, qualityVal);
            LOG.info("Assumption extraction done: summary={} assumptions={} risks={} quality={}",
                summaryVal.length(), assumptionsVal.length(), risksVal.length(), qualityVal);

        } else {
            ctx.put(DiagnosisKeys.ASSUMPTIONS, "");
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_ASSUMPTIONS, "[假设提取] 失败", "neutral");
            ctx.put(DiagnosisKeys.ERROR_ASSUMPTIONS, "both attempts failed");
        }
    }

    /** Build assumption context for injection into Manager / PM context. */
    public static String buildContext(FlowContext ctx) {
        String summary = NodeOutput.output(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_ASSUMPTIONS);
        String assumptions = ctx.<String>getAs(DiagnosisKeys.ASSUMPTIONS);
        String risks = ctx.<String>getAs(DiagnosisKeys.ASSUMPTION_RISKS);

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
    public static final String ASSUMPTION_SHORT_PROMPT = """
        Review the analyst reports below. Identify the 2-3 most critical
        implicit assumptions. For each: state the assumption, which report
        makes it, and rate reliability (high/medium/low). Write a concise
        summary in Chinese.

        Output JSON:
        {"llm_assumption_summary":"<中文: 论点成立所依赖的最脆弱假设, 并指出其可观测的验证/证伪方式>","llm_critical_assumptions":[
          {"assumption":"<statement>","source":"<analyst>","reliability":"high|medium|low","impactIfWrong":"critical|significant|minor","howToVerify":"<>"}
        ],"llm_assumption_key_risks":["<>"],"llm_assumption_quality":"rigorous|adequate|superficial"}
        """;

    public static final String ASSUMPTION_PROMPT = """
        Review the 7 analyst reports and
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
          "llm_assumption_summary": "<中文: 从假设可靠性角度对本次分析质量的总体评估, 须点名最脆弱的假设>",
          "llm_critical_assumptions": [
            {
              "assumption": "<statement>",
              "source": "<which analyst/report>",
              "reliability": "high|medium|low",
              "impactIfWrong": "critical|significant|minor",
              "howToVerify": "<what data would prove or disprove this?>"
            }
          ],
          "contradictions": ["<assumption A from report X contradicts assumption B from report Y>", ...],
          "llm_assumption_key_risks": ["<risk if critical assumptions are wrong>", ...],
          "llm_assumption_quality": "rigorous|adequate|superficial"
        }
        """ + "\n" + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity();
}
