package com.jujin.harness.diagnosis.dag;

/**
 * 节点降级文案的唯一定义（审计：CompletenessGate 与 DiagnosisGraph.checkDegraded
 * 曾各存一份 marker 列表且不一致——"无分析" 只在一侧，risk 失败的
 * "风险辩论 R1 失败" 两侧都漏判，full 两轮 risk 全挂仍 degraded=false）。
 */
public final class DegradedSignals {

    private DegradedSignals() {}

    public static boolean isDegradedText(String text) {
        if (text == null) return false;
        String t = text.trim();
        return t.contains("辩论失败")
            || t.contains("评估失败")
            || t.contains("分析失败")
            || t.contains("暂不可用")
            || "无分析".equals(t)
            || (t.contains("风险辩论") && t.contains("失败"));
    }
}
