package com.jujin.agent.analysis.debate;

import com.jujin.agent.analysis.KEY;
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
            String bullArg = ctx.<String>getAs(KEY.debate_argument("bull", r));
            String bearArg = ctx.<String>getAs(KEY.debate_argument("bear", r));
            String bullConv = ctx.<String>getAs(KEY.debate_conviction("bull", r));
            String bearConv = ctx.<String>getAs(KEY.debate_conviction("bear", r));
            String bullConf = ctx.<String>getAs(KEY.debate_confidence("bull", r));
            String bearConf = ctx.<String>getAs(KEY.debate_confidence("bear", r));

            if (r > 0) sb.append("───\n");
            sb.append("R")
                .append(r + 1)
                .append(" ");
            sb.append("多方(conv=")
                .append(bullConv != null ? bullConv : "?")
                .append(bullConf != null ? " conf=" + bullConf : "")
                .append("): ")
                .append(firstSentence(bullArg))
                .append("\n\n");
            sb.append("空方(conv=")
                .append(bearConv != null ? bearConv : "?")
                .append(bearConf != null ? " conf=" + bearConf : "")
                .append("): ")
                .append(firstSentence(bearArg))
                .append("\n");
        }
        return sb.toString();
    }

    /** Summarize risk debate across all rounds. */
    public static String summarizeRisk(FlowContext ctx, int riskRounds) {
        if (!isEnabled()) return rawRisk(ctx, riskRounds);
        var sb = new StringBuilder("=== 风险结论 (压缩) ===\n");
        for (int r = 0; r < riskRounds; r++) {
            if (r > 0) sb.append("───\n");
            sb.append("R")
                .append(r + 1)
                .append("\n");
            for (String stance : new String[] {
                "aggressive",
                "conservative",
                "neutral",
            }) {
                String arg = ctx.<String>getAs(
                    KEY.risk_argument(stance, r)
                );
                String pos = ctx.<String>getAs(KEY.risk_position(stance, r));
                String conf = ctx.<String>getAs(KEY.risk_confidence(stance, r));
                sb.append("  ")
                    .append(label(stance))
                    .append("(pos ")
                    .append(pos != null ? pos + "%" : "?")
                    .append(conf != null ? ", conf " + conf : "")
                    .append("): ")
                    .append(firstSentence(arg))
                    .append("\n");
            }
        }
        return sb.toString();
    }

    // ── Helpers ────────────────────────────────────────────

    private static boolean isEnabled() {
        String v = System.getProperty("DIAGNOSIS_DEBATE_COMPRESS");
        if (v == null) v = System.getenv("DIAGNOSIS_DEBATE_COMPRESS");
        if (v == null) v = System.getenv("FREEWAY_DIAGNOSIS_DEBATE_COMPRESS");
        return !"false".equalsIgnoreCase(v != null ? v : "false");
    }

    private static String firstSentence(String text) {
        if (text == null || text.isBlank()) return "(无)";
        // Take up to first period, or first 80 chars
        int dot = text.indexOf("。");
        int newline = text.indexOf("\n");
        int end =
            dot > 0
                ? dot + 1
                : newline > 0
                  ? newline
                  : Math.min(80, text.length());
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
            sb.append("R")
                .append(r + 1)
                .append(" 多方: ")
                .append(ctx.<String>getOrDefault(KEY.debate_argument("bull", r), ""))
                .append("\n");
            sb.append("R")
                .append(r + 1)
                .append(" 空方: ")
                .append(ctx.<String>getOrDefault(KEY.debate_argument("bear", r), ""))
                .append("\n");
        }
        return sb.toString();
    }

    private static String rawRisk(FlowContext ctx, int rounds) {
        var sb = new StringBuilder("=== 风险辩论 (多轮) ===\n");
        for (int r = 0; r < rounds; r++) {
            sb.append("第")
                .append(r + 1)
                .append("轮:\n");
            sb.append("  激进: ")
                .append(
                    ctx.<String>getOrDefault(
                        KEY.risk_argument("aggressive", r),
                        ""
                    )
                )
                .append("\n");
            sb.append("  保守: ")
                .append(
                    ctx.<String>getOrDefault(
                        KEY.risk_argument("conservative", r),
                        ""
                    )
                )
                .append("\n");
            sb.append("  中性: ")
                .append(
                    ctx.<String>getOrDefault(
                        KEY.risk_argument("neutral", r),
                        ""
                    )
                )
                .append("\n");
        }
        return sb.toString();
    }
}
