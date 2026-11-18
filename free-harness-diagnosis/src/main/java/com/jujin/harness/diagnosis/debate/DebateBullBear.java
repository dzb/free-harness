package com.jujin.harness.diagnosis.debate;

import com.jujin.harness.diagnosis.role.AnalystRegistry;
import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.prompt.MarketLabels;
import com.jujin.harness.diagnosis.prompt.PromptUtils;
import com.jujin.harness.diagnosis.prompt.StyleDirectives;
import com.jujin.harness.market.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class DebateBullBear {

    private static final Logger LOG = LoggerFactory.getLogger(
        DebateBullBear.class
    );

    /** Non-final prior debate rounds are carried in condensed form. */
    private static final int CONDENSED_PRIOR_ROUND_CHARS = 160;
    private static final List<AnalystRegistry.Entry> ANALYSTS =
        AnalystRegistry.ALL;

    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;

    @Inject
    public DebateBullBear(
        LlmClient fastLlm,
        DiagnosisMemory memory
    ) {
        this.fastLlm = fastLlm;
        this.memory = memory;
    }

    public void runDebateRound(String side, int round, FlowContext ctx) {
        if (side.equals("bull")) bullRound(round, ctx);
        else bearRound(round, ctx);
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
        long t0 = System.nanoTime();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        String nodeKey = side + "_" + round;

        String stance = side.equals("bull") ? "bullish" : "bearish";

        LOG.info("Debate {} R{} starting for {}", side, round + 1, code);

        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, side);
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }

        String conflicts = ctx.<String>getAs(DiagnosisKeys.THESIS_CONFLICTS);
        var ctx2 = new StringBuilder(memCtx);
        if (conflicts != null && !conflicts.isBlank() && !"[]".equals(conflicts.strip())) {
            ctx2.append("=== 识别的矛盾 (辩论重点) ===\n")
                .append("以下矛盾由研究总监在分析报告中识别。你的辩论必须针对这些矛盾展开。\n")
                .append(conflicts).append("\n\n");
        }
        ctx2.append(buildAnalystDigest(ctx))
            .append("\n=== 投资论点 ===\n")
            .append(com.jujin.harness.diagnosis.dag.NodeOutput.thesisDigest(ctx))
            .append("\n\n--- 辩论历史 ---\n");

        for (int pr = 0; pr < round; pr++) {
            String pb = ctx.<String>getAs(DiagnosisKeys.debate_argument("bull", pr));
            String pe = ctx.<String>getAs(DiagnosisKeys.debate_argument("bear", pr));
            // Prior rounds are carried compressed: the full text of every earlier round
            // made context grow O(N²) across the 6 debate calls while adding little —
            // only the previous round still needs its full detail for point-by-point
            // rebuttal, and that one is quoted in full below.
            boolean lastRound = pr == round - 1;
            if (pb != null) ctx2.append("\n第").append(pr + 1).append("轮多方: ")
                .append(lastRound ? pb : PromptUtils.clip(pb, CONDENSED_PRIOR_ROUND_CHARS))
                .append("\n");
            if (pe != null) ctx2.append("第").append(pr + 1).append("轮空方: ")
                .append(lastRound ? pe : PromptUtils.clip(pe, CONDENSED_PRIOR_ROUND_CHARS))
                .append("\n");
        }
        if (round > 0) ctx2.append("\n⚠️ 第")
            .append(round + 1)
            .append(
                "轮：深入挖掘新视角，不要重复之前观点。逐点回应对方上一轮论点。\n"
            );

        if (!isFirstSpeaker) {
            String thisBull = ctx.<String>getAs(DiagnosisKeys.debate_argument("bull", round));
            ctx2.append("\n本轮多方观点: ")
                .append(thisBull != null ? thisBull : "暂无")
                .append("\n");
        }

        JsonObject r = null;
        try {
            r = fastLlm.chatStructured(
                debatePrompt(market, stance,
                    ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_ID, "value")),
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
            String fallback = "（" + side + "方第" + (round + 1) + "轮辩论内容生成异常）";
            String arg = NodeOutput.nv(r, DiagnosisKeys.LLM_DEBATE_ARGUMENT, fallback);
            if (fallback.equals(arg)) {
                LOG.warn("{} debate R{} argument field missing in LLM response", side, round + 1);
            }
            ctx.put(DiagnosisKeys.debate_argument(side, round), arg);
            ctx.put(DiagnosisKeys.debate_conviction(side, round),
                com.jujin.harness.diagnosis.dag.Sentiments
                    .grade(NodeOutput.nv(r, DiagnosisKeys.LLM_DEBATE_CONVICTION, "medium")));
            ctx.put(DiagnosisKeys.debate_confidence(side, round),
                com.jujin.harness.diagnosis.dag.Sentiments
                    .grade(NodeOutput.nv(r, DiagnosisKeys.LLM_DEBATE_CONFIDENCE, "medium")));
            // Rebuttal + price path — what makes the debate adversarial rather than parallel monologue
            Object rebuttal = r.get(DiagnosisKeys.LLM_DEBATE_REBUTTAL);
            if (rebuttal != null) ctx.put(DiagnosisKeys.debate_rebuttal(side, round), rebuttal.toString());
            Object pricePath = r.get(DiagnosisKeys.LLM_DEBATE_PRICE_PATH);
            if (pricePath != null)
                ctx.put(DiagnosisKeys.debate_price_path(side, round), pricePath.toString());
            String falsifier = NodeOutput.nv(r, "llm_falsifier", "");
            if (!falsifier.isBlank()) ctx.put(DiagnosisKeys.falsifier(nodeKey), falsifier);
            NodeOutput.put(ctx, nodeKey, arg, stance);
            LOG.info(
                "{} debate R{} done for {} ({} ms)",
                side,
                round + 1,
                code,
                (System.nanoTime() - t0) / 1_000_000
            );
        } else {
            // Symmetric with the success path: every contract key is written so the
            // completeness gate measures pipeline structure rather than LLM
            // availability. A degraded round stays a soft failure (no error_ key —
            // debate rounds have no ERROR_* constant and must not abort the run).
            ctx.put(DiagnosisKeys.debate_argument(side, round), side + "辩论失败");
            ctx.put(DiagnosisKeys.debate_conviction(side, round), "low");
            ctx.put(DiagnosisKeys.debate_confidence(side, round), "low");
            NodeOutput.put(ctx, nodeKey, side + "辩论失败", "neutral");
        }
    }

    public static String buildAnalystReportContext(FlowContext ctx) {
        return buildAnalystReportContext(ctx, Integer.MAX_VALUE);
    }

    /**
     * Compact analyst digest — each role reduced to its conclusion plus the numbers
     * behind it, clipped by that role's weight for the active style.
     *
     * <p>For consumers that need the analysts' CONCLUSIONS but not their full prose
     * (the 12 debate rounds, observer, neutral referee, catalyst, assumptions).
     * Shipping all 7 full reports to each of those cost ~86k characters of duplicated
     * context per diagnosis. Full text still goes to the Manager (synthesis) and the
     * PM (final decision), which are the only nodes that need it.
     */
    public static String buildAnalystDigest(FlowContext ctx) {
        var sb = new StringBuilder("=== 分析师结论摘要 (按风格权重裁剪证据量) ===\n");
        String styleCtx = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_CTX, "");
        for (var a : ANALYSTS) {
            String report = NodeOutput.output(ctx, a.role());
            double w = AnalystRegistry.weightFor(a.role(), styleCtx);
            int conf = ctx.get(DiagnosisKeys.confidence(a.role())) != null
                ? NodeOutput.confidence(ctx, a.role()) : -1;
            String sentiment = NodeOutput.sentiment(ctx, a.role());
            // 传输层（2026-11-16）：优先要点摘要（≤150 字），无则按权重裁剪报告。
            String digest = ctx.<String>getAs(DiagnosisKeys.digest(a.role()));
            int clip = w >= 1.2 ? 420 : 200;
            String body = digest != null && !digest.isBlank()
                ? digest : PromptUtils.clip(report, clip);

            sb.append("- ").append(a.label()).append(" [权重")
              .append("%.1f".formatted(w));
            if (conf >= 0) sb.append(" 置信").append(conf);
            if (sentiment != null && !sentiment.isBlank()) sb.append(' ').append(sentiment);
            sb.append("] ").append(body).append('\n');
        }
        return sb.toString();
    }

    /**
     * Weight-aware full-report context: high-weight roles are quoted at
     * {@code highWeightChars}, the rest at {@code lowWeightChars}. Gives the PM the
     * evidence it must weigh while trimming roles the active style treats as noise.
     */
    public static String buildAnalystReportContextWeighted(FlowContext ctx,
                                                           int highWeightChars,
                                                           int lowWeightChars) {
        return buildAnalystReportContext(ctx, -1, highWeightChars, lowWeightChars);
    }

    /**
     * Raw analyst reports, annotated with each role's style weight and self-assessed
     * confidence so consumers can actually discount weak or off-style reports.
     *
     * @param maxCharsPerReport cap per report (use a small value for prompt-length
     *                          sensitive consumers such as the PM); {@code Integer.MAX_VALUE}
     *                          for the full text
     */
    public static String buildAnalystReportContext(FlowContext ctx, int maxCharsPerReport) {
        return buildAnalystReportContext(ctx, maxCharsPerReport, -1, -1);
    }

    private static String buildAnalystReportContext(FlowContext ctx, int flatCap,
                                                    int highWeightChars, int lowWeightChars) {
        var sb = new StringBuilder();
        String qGate = ctx.<String>getOrDefault(DiagnosisKeys.QUALITY_SUMMARY, "");
        if (!qGate.isBlank()) sb.append(
            "=== 数据质量评估 (评级低或含失败标记的报告需降权使用) ===\n"
        )
            .append(qGate)
            .append("\n\n");

        String styleCtx = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_CTX, "");
        sb.append("=== 7份原始分析师报告 (含风格权重与自评置信度) ===\n");
        for (var a : ANALYSTS) {
            String report = NodeOutput.output(ctx, a.role());
            double weight = AnalystRegistry.weightFor(a.role(), styleCtx);
            int conf = ctx.get(DiagnosisKeys.confidence(a.role())) != null
                ? NodeOutput.confidence(ctx, a.role()) : -1;

            sb.append("### ").append(a.label()).append("分析师")
              .append(" [权重 ").append("%.1f".formatted(weight));
            if (conf >= 0) sb.append(", 自评置信度 ").append(conf).append("%");
            sb.append("] ###\n");
            String body = report != null ? report : "无";
            int cap = flatCap >= 0
                ? flatCap
                : (weight >= 1.2 ? highWeightChars : lowWeightChars);
            sb.append(PromptUtils.clip(body, cap)).append("\n\n");
        }
        return sb.toString();
    }

    private static String debatePrompt(Market m, String stance, String style) {
        String label = MarketLabels.marketLabel(m);
        String opposite = stance.equals("bullish") ? "bearish" : "bullish";
        // 身份句单源（2026-11-17）：bull/bear advocate 经 RoleSpec 渲染
        String identity = "bullish".equals(stance)
            ? com.jujin.harness.diagnosis.prompt.RoleSpec.ID_DEBATE_BULL
            : com.jujin.harness.diagnosis.prompt.RoleSpec.ID_DEBATE_BEAR;
        return (
            com.jujin.harness.diagnosis.prompt.RoleSpec.openingOf(identity, label)
            + " Argue within the " + StyleDirectives.identity(style)
            + " philosophy. Review the investment thesis and debate history below.\n\n" +
            "本风格最看重的证据维度: " +
            StyleDirectives.evidenceDimensions(style) +
            " — 论证必须落在这些维度上。\n\n" +
            "Your job — 3 things only, keep it tight:\n" +
            "1. ARGUE from the " +
            stance +
            " perspective, citing SPECIFIC numbers (target ~200 字, 不要展开成文章)\n" +
            "2. REBUT the weakest specific claim from the opposing side (quote it, one sentence)\n" +
            "3. Give 上行/基准/下行 三档目标价与概率 + 什么可观测信号会让你认输\n\n" +
            "No hedging (\"可能/或将/不排除\"). Use \"若 X 则 Y\" with observable X.\n\n" +
            "Output ONLY this compact JSON (no extra fields, no markdown fences):\n" +
            debateOutputSpec()
            // 辩论吃的是分析师报告（含外部新闻原文）→ 必须同样受数据免疫纪律约束
            + "\n" + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity()
        );
    }

    /**
     * The JSON output contract — one source of truth for the template keys.
     * {@code DebatePromptKeyConsistencyTest} asserts these keys are exactly the
     * constants this class reads back (audit 1.1: prompt said "rebuttal" while
     * code read "llm_debate_rebuttal", so the feature never fired).
     */
    static String debateOutputSpec() {
        return "{\"llm_debate_argument\":\"<中文论证, 引用数字, 不超过200字>\"," +
            "\"llm_debate_conviction\":\"high|medium|low\"," +
            "\"llm_debate_confidence\":\"high|medium|low\"," +
            "\"llm_debate_rebuttal\":\"<一句话反驳对方最弱论点>\"," +
            "\"llm_debate_price_path\":\"上行<价>(<概率>%) / 基准<价>(<概率>%) / 下行<价>(<概率>%)\"," +
            "\"llm_falsifier\":\"<什么可观测事件出现则你这一方认输>\"}";
    }
}
