package com.jujin.harness.diagnosis.store;
import com.jujin.harness.diagnosis.ability.DiagnosisHistoryAbility;

import java.util.Map;

/**
 * 诊断记录 → 中文可读摘要（单一口径）。
 *
 * <p>消费方：{@link DiagnosisHistoryAbility}（query_diagnosis 工具返回）与
 * ChatAgent（当日诊断回显）。此前两处手写且细节漂移（截断 200 vs 400），
 * 2026-11-07 审计后收敛于此；后缀/包装（如"如需重新诊断"提示）由调用方追加。
 */
public final class DiagnosisSummaryFormatter {

    private DiagnosisSummaryFormatter() {}

    /**
     * 诊断记录 → 中文可读摘要（全字段，2026-11-17 统一）。
     *
     * <p>此前只有 决策/置信/仓位/reasoning 截断——keyFactor/失效条件/置信度依据/
     * 降级标记全部缺失，导致 chat 诊断输出与命令式渲染（TUI/DiagnosisPanel）
     * 深度不一致。{@code reasoningMax ≤ 0} = 不截断。
     *
     * @param keyFactorMax keyFactor 截断长度（0 = 不截断）
     */
    public static String format(Map<String, Object> diag, int reasoningMax, int keyFactorMax) {
        var sb = new StringBuilder();
        sb.append("股票：").append(diag.get("name")).append(" (").append(diag.get("code")).append(")\n");
        sb.append("诊断日期：").append(diag.get("date")).append("\n");
        sb.append("决策：").append(diag.get("decision")).append("\n");
        sb.append("置信度：").append(diag.get("confidence")).append("%\n");
        if (diag.get("position") instanceof Number n && n.intValue() > 0) {
            sb.append("建议仓位：").append(n.intValue()).append("%\n");
        }
        if ("true".equalsIgnoreCase(String.valueOf(diag.get("degraded")))) {
            sb.append("⚠ 降级：部分节点失败，结论强度受限\n");
        }
        if (diag.get("keyFactor") instanceof String kf && !kf.isBlank()) {
            sb.append("\n关键因子：")
                .append(keyFactorMax > 0 && kf.length() > keyFactorMax
                    ? kf.substring(0, keyFactorMax) + "…" : kf)
                .append('\n');
        }
        if (diag.get("reasoning") instanceof String s && !s.isBlank()) {
            sb.append("\n诊断摘要：")
                .append(reasoningMax > 0 && s.length() > reasoningMax
                    ? s.substring(0, reasoningMax) + "…" : s)
                .append('\n');
        }
        if (diag.get("invalidation") instanceof String inv && !inv.isBlank()) {
            sb.append("\n失效条件（可证伪）：").append(inv).append('\n');
        }
        if (diag.get("confidenceBasis") instanceof String cb && !cb.isBlank()) {
            sb.append("\n置信度依据：").append(cb).append('\n');
        }
        return sb.toString();
    }

    /** 兼容重载（reasoning 截断，无 keyFactor 截断）。 */
    public static String format(Map<String, Object> diag, int reasoningMax) {
        return format(diag, reasoningMax, 0);
    }
}
