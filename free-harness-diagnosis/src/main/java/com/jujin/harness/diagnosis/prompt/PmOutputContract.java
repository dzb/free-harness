package com.jujin.harness.diagnosis.prompt;

import com.jujin.harness.diagnosis.dag.DiagnosisKeys;

import java.util.List;

/**
 * PM 决策输出契约 — DAG 与 PM loop 双路径单源。
 *
 * <p>此前两条路径各写一套 JSON 模板靠注释人工对齐（"字段与 DAG 的 PM 输出对齐"），
 * 字段增删与措辞漂移无报警。现在字段语义一处定义，两条路径各自渲染键名：
 * DAG = {@code llm_pm_*} 前缀（进 FlowContext，消费方按 {@link DiagnosisKeys} 读）；
 * PM loop = 裸键（{@code parseResult} 直接解析）。字段集合差异显式声明：
 * DAG 独有 {@code dissent_ruling}（有中立裁判输入），PM loop 独有
 * {@code assumptions}/{@code plan}（日常诊断完整性要求）。
 *
 * <p>字段增删 = 改 {@link #FIELDS} 一处 + 同步两路消费方，{@code PmContractTest}
 * 双向钉住（渲染块含键 ⇔ 表内声明）。
 */
public final class PmOutputContract {

    private PmOutputContract() {}

    /** 五档决策枚举（两路共用，顺序即档位全序）。 */
    public static final String DECISION_TIERS = "BUY|OVERWEIGHT|HOLD|UNDERWEIGHT|SELL";

    /**
     * 单字段契约。
     *
     * @param loopKey     PM loop 裸键（null = 该路径不输出）
     * @param dagKey      DAG llm_pm_ 前缀键（null = 该路径不输出）
     * @param placeholder JSON 占位说明（两路统一措辞——差异只在键名）
     * @param note        字段语义（文档用）
     */
    public record Field(String loopKey, String dagKey, String placeholder, String note) {
        public boolean inLoop() { return loopKey != null; }
        public boolean inDag() { return dagKey != null; }
    }

    /** 字段表——顺序即两路输出顺序；增删须同步消费方并跑 PmContractTest。 */
    public static final List<Field> FIELDS = List.of(
        new Field("decision", DiagnosisKeys.LLM_PM_DECISION,
            "\"" + DECISION_TIERS + "\"", "五档决策"),
        new Field("confidence", DiagnosisKeys.LLM_PM_CONFIDENCE,
            "<1-100>", "置信度（锚点依据见 confidenceBasis）"),
        new Field("position", DiagnosisKeys.LLM_PM_POSITION,
            "<0-100 的建议仓位百分比; HOLD 时给现有仓位建议>", "目标仓位（0 合法=空仓）"),
        new Field("keyFactor", DiagnosisKeys.LLM_PM_KEY_FACTOR,
            "<决定本次判断的唯一最关键因素, 一句话>", "关键因子"),
        new Field("reasoning", DiagnosisKeys.LLM_PM_REASONING,
            "<结构化论证: 核心依据 → 具体证据(含数字) → 分歧裁决>", "论证"),
        new Field(null, DiagnosisKeys.LLM_PM_DISSENT_RULING,
            "<对中立裁判指出的核心分歧的裁决与理由; 若无分歧则写'无重大分歧'>",
            "分歧裁决（仅 DAG：有中立裁判/辩论输入）"),
        new Field("invalidation", DiagnosisKeys.LLM_PM_INVALIDATION,
            "<什么价格/事件/数据出现时本判断失效并应离场, 须具体可观测>", "失效条件"),
        new Field("confidenceBasis", DiagnosisKeys.LLM_PM_CONFIDENCE_BASIS,
            "<置信度锚点: 说明落在高/中/低哪一档, 以及依据>", "置信度依据"),
        new Field("assumptions", null,
            "[\"本判断依赖的 1-3 条关键假设（若某条不成立则结论变）\"]",
            "关键假设（仅 PM loop：日常诊断完整性）"),
        new Field("plan", null,
            "<执行计划（一段话）: 入场区间/加仓节奏/止损位/目标位/持仓周期；"
                + "HOLD 时写'现有仓位如何处理 + 什么条件下转为买入/卖出'>",
            "执行计划（仅 PM loop：日常诊断完整性）"));

    /** DAG PM 输出 JSON 块（键 = dagKey）。 */
    public static String dagJsonBlock() {
        return jsonBlock(Field::dagKey);
    }

    /** PM loop 输出 JSON 块（键 = loopKey）。 */
    public static String loopJsonBlock() {
        return jsonBlock(Field::loopKey);
    }

    private static String jsonBlock(java.util.function.Function<Field, String> keyOf) {
        var sb = new StringBuilder("Output as JSON:\n{\n");
        for (var f : FIELDS) {
            String key = keyOf.apply(f);
            if (key == null) continue;
            sb.append("  \"").append(key).append("\": ").append(f.placeholder())
                .append(",\n");
        }
        int len = sb.length();
        return sb.delete(len - 2, len).append("\n}\n").toString();
    }
}
