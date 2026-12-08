package com.jujin.harness.agent.approval;

/**
 * 人工审批动作 —— 宿主向引擎声明的「这一步怎么处置」。
 *
 * <p>吸收自 solon-ai {@code HITLAction} 的三态设计：批准、拒绝、跳过。
 * 三态不是语法糖——拒绝与跳过在模型侧语义不同：
 * <ul>
 *   <li>{@link #APPROVE} 执行工具（可带参数修正）</li>
 *   <li>{@link #REJECT} 不执行，并要求模型不要重试该操作（用户明确否决）</li>
 *   <li>{@link #SKIP} 不执行，但允许模型换一种方式继续（用户暂时不想做）</li>
 * </ul>
 */
public enum ApprovalAction {
    APPROVE,
    REJECT,
    SKIP;

    /**
     * 协议值解析（兼容历史 {@code allow}/{@code deny} 与常见 yes/no）。
     *
     * <p>空值返回 {@code null}（调用方判定"本次输入不是审批决策"）；
     * 不识别的值抛 {@link IllegalArgumentException}，由 HTTP 层回 400，
     * 绝不静默当作拒绝——脏值静默降级会把 UI 拼写错误变成"用户拒绝了"。
     */
    public static ApprovalAction parse(String value) {
        if (value == null || value.isBlank()) return null;
        return switch (value.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "approve", "allow", "yes", "y", "true", "1" -> APPROVE;
            case "reject", "deny", "no", "n", "false", "0" -> REJECT;
            case "skip", "s" -> SKIP;
            default -> throw new IllegalArgumentException("未知审批动作: " + value);
        };
    }
}
