package com.jujin.agent.analyst;

import com.jujin.freeway.flow.FlowContext;
import java.util.List;

/**
 * Hard quality gates on analyst reports — checks minimum length and
 * failure markers before reports are passed to the LLM manager.
 */
public final class QualityGateService {

    static final int MIN_REPORT_LENGTH = 200;
    static final List<String> FAILURE_MARKERS = List.of(
        "无法获取", "I cannot retrieve", "I don't have access",
        "unable to fetch", "工具调用失败", "无分析", "分析失败", "暂不可用"
    );

    public record Snapshot(String summary, int failCount, int totalChars) {}

    /** Evaluate all 7 analyst reports, assign A–F grades, return snapshot. */
    public Snapshot assess(FlowContext ctx, List<AnalystRegistry.Entry> analysts, String code) {
        var hardSummary = new StringBuilder();
        int failCount = 0, totalChars = 0;

        for (var a : analysts) {
            String report = NodeOutput.output(ctx, a.role());
            String reportText = report != null ? report : "";
            int len = reportText.length();
            totalChars += len;

            boolean tooShort = len < MIN_REPORT_LENGTH;
            int markers = 0;
            for (String m : FAILURE_MARKERS) {
                if (reportText.contains(m)) markers++;
            }
            boolean hasFailures = markers > 0 && (len - markers * 20) < MIN_REPORT_LENGTH;

            String grade;
            if (len == 0) { grade = "F"; failCount++; }
            else if (hasFailures) { grade = "D"; failCount++; }
            else if (tooShort) { grade = "C"; }
            else if (markers > 0) { grade = "B"; }
            else { grade = "A"; }

            hardSummary.append("- ").append(a.label()).append(": [").append(grade).append("] ")
                .append(len).append(" chars");
            if (markers > 0) hardSummary.append(" (").append(markers).append(" failure markers)");
            hardSummary.append("\n");
        }

        String summary = "## 数据质量门控\n\n"
            + "**标的**: " + code + "\n\n"
            + "### 硬检查\n" + hardSummary + "\n"
            + (failCount >= 4 ? "(跳过LLM复审 — " + failCount + "/7 报告未通过硬检查)\n" : "");
        return new Snapshot(summary, failCount, totalChars);
    }
}
