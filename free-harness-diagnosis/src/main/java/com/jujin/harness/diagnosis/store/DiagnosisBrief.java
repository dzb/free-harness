package com.jujin.harness.diagnosis.store;

import java.util.Map;

/**
 * 诊断记录 → 中文可读摘要（单一口径）。
 *
 * <p>消费方：{@link DiagnosisHistoryAbility}（query_diagnosis 工具返回）与
 * ChatAgent（当日诊断回显）。此前两处手写且细节漂移（截断 200 vs 400），
 * 2026-11-07 审计后收敛于此；后缀/包装（如"如需重新诊断"提示）由调用方追加。
 */
public final class DiagnosisBrief {

    private DiagnosisBrief() {}

    /** @param reasoningMax 摘要截断长度（字符）。 */
    public static String format(Map<String, Object> diag, int reasoningMax) {
        var sb = new StringBuilder();
        sb.append("股票：").append(diag.get("name")).append(" (").append(diag.get("code")).append(")\n");
        sb.append("诊断日期：").append(diag.get("date")).append("\n");
        sb.append("决策：").append(diag.get("decision")).append("\n");
        sb.append("置信度：").append(diag.get("confidence")).append("%\n");
        if (diag.get("position") instanceof Number n && n.intValue() > 0) {
            sb.append("建议仓位：").append(n.intValue()).append("%\n");
        }
        if (diag.get("reasoning") instanceof String s && !s.isBlank()) {
            sb.append("\n诊断摘要：")
                .append(s.length() > reasoningMax ? s.substring(0, reasoningMax) + "…" : s)
                .append('\n');
        }
        return sb.toString();
    }
}
