package com.jujin.harness.agent.approval;

/**
 * 会话级审批模式 —— 吸收 soloncode {@code --permission-mode} 的按会话粒度，
 * 但只保留 free-harness 真正需要的三档（不提供"绕过一切"的 bypass）。
 *
 * <ul>
 *   <li>{@link #ASK}（缺省）：按工具 owner 策略走；写操作弹审批</li>
 *   <li>{@link #AUTO}：自动批准可逆写操作；{@code alwaysAsk} 工具仍询问</li>
 *   <li>{@link #READONLY}：只读会话——所有非只读工具直接拒绝，不弹审批</li>
 * </ul>
 *
 * <p>模式不能压过用户显式 DENY/ASK 规则，也不能绕过工具自带的 {@code alwaysAsk}
 * 硬闸（真实资金/不可恢复/重资源操作必须每次确认）。
 */
public enum ApprovalMode {
    ASK,
    AUTO,
    READONLY;

    public static ApprovalMode parse(String value) {
        if (value == null || value.isBlank()) return ASK;
        return switch (value.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "ask", "default", "manual" -> ASK;
            case "auto", "autoapprove", "auto-approve", "accept" -> AUTO;
            case "readonly", "read-only", "plan" -> READONLY;
            default -> throw new IllegalArgumentException("未知审批模式: " + value);
        };
    }

    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
