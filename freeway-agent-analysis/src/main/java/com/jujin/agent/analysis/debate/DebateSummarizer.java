package com.jujin.agent.analysis.debate;

import com.jujin.agent.analysis.DiagnosisKeys;
import com.jujin.freeway.flow.FlowContext;

/**
 * Compresses raw debate and risk debate text into a compact summary for the PM.
 *
 * <p>Strategy: for each round, extract only conviction, sentiment, and the first
 * sentence (~80 chars) of each argument. For risk debate, extract suggestedPosition.
 *
 * <p>Goal: reduce PM context by 60-70% while preserving decision-relevant signals.
 */
public final class DebateSummarizer {

    private DebateSummarizer() {}

    /**
     * Summarize bull/bear debate across all rounds.
     * Returns compact text or full raw text if compression is disabled.
     */
    public static String summarizeDebate(FlowContext ctx, int debateRounds) {
        if (!isEnabled()) return rawDebate(ctx, debateRounds);
        var sb = new StringBuilder("=== 辩论结论 (压缩) ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String bullArg = ctx.<String>getAs(DiagnosisKeys.debateArgument("bull", r));
            String bearArg = ctx.<String>getAs(DiagnosisKeys.debateArgument("bear", r));
            String bullConv = ctx.<String>getAs(DiagnosisKeys.debateConviction("bull", r));
            String bearConv = ctx.<String>getAs(DiagnosisKeys.debateConviction("bear", r));

            sb.append("R").append(r + 1).append(" ");
            sb.append("多方(").append(bullConv != null ? bullConv : "?").append("): ")
                .append(firstSentence(bullArg)).append("\n");
            sb.append("   空方(").append(bearConv != null ? bearConv : "?").append("): ")
                .append(firstSentence(bearArg)).append("\n");
        }
        return sb.toString();
    }

    /** Summarize risk debate across all rounds. */
    public static String summarizeRisk(FlowContext ctx, int riskRounds) {
        if (!isEnabled()) return rawRisk(ctx, riskRounds);
        var sb = new StringBuilder("=== 风险结论 (压缩) ===\n");
        for (int r = 0; r < riskRounds; r++) {
            sb.append("R").append(r + 1).append(" ");
            for (String stance : new String[]{"aggressive", "conservative", "neutral"}) {
                String arg = ctx.<String>getAs(DiagnosisKeys.riskArgument(stance, r));
                String pos = ctx.<String>getAs(DiagnosisKeys.riskPosition(stance, r));
                sb.append(label(stance)).append("(pos ")
                    .append(pos != null ? pos + "%" : "?")
                    .append("): ").append(firstSentence(arg)).append(" | ");
            }
            sb.setLength(sb.length() - 3); // remove trailing " | "
            sb.append("\n");
        }
        return sb.toString();
    }

    // ── Helpers ────────────────────────────────────────────

    private static boolean isEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("DIAGNOSIS_DEBATE_COMPRESS", "false"));
    }

    private static String firstSentence(String text) {
        if (text == null || text.isBlank()) return "(无)";
        // Take up to first period, or first 80 chars
        int dot = text.indexOf("。");
        int newline = text.indexOf("\n");
        int end = dot > 0 ? dot + 1 : newline > 0 ? newline : Math.min(80, text.length());
        return text.substring(0, end).replace("\n", " ").strip();
    }

    private static String label(String stance) {
        return switch (stance) {
            case "aggressive" -> "激进";
            case "conservative" -> "保守";
            default -> "中性";
        };
    }

    private static String rawDebate(FlowContext ctx, int rounds) {
        var sb = new StringBuilder("=== 多轮辩论摘要 ===\n");
        for (int r = 0; r < rounds; r++) {
            sb.append("R").append(r + 1).append(" 多方: ")
                .append(ctx.<String>getOrDefault(DiagnosisKeys.debateArgument("bull", r), "")).append("\n");
            sb.append("R").append(r + 1).append(" 空方: ")
                .append(ctx.<String>getOrDefault(DiagnosisKeys.debateArgument("bear", r), "")).append("\n");
        }
        return sb.toString();
    }

    private static String rawRisk(FlowContext ctx, int rounds) {
        var sb = new StringBuilder("=== 风险辩论 (多轮) ===\n");
        for (int r = 0; r < rounds; r++) {
            sb.append("第").append(r + 1).append("轮:\n");
            sb.append("  激进: ").append(ctx.<String>getOrDefault(DiagnosisKeys.riskArgument("aggressive", r), "")).append("\n");
            sb.append("  保守: ").append(ctx.<String>getOrDefault(DiagnosisKeys.riskArgument("conservative", r), "")).append("\n");
            sb.append("  中性: ").append(ctx.<String>getOrDefault(DiagnosisKeys.riskArgument("neutral", r), "")).append("\n");
        }
        return sb.toString();
    }
}
