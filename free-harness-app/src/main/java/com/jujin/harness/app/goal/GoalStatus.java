package com.jujin.harness.app.goal;

import java.util.Locale;

/**
 * 会话目标状态（单会话单槽）。
 *
 * <pre>
 *   PURSUING ⇄ PAUSED
 *      │  ⇅
 *      │ BLOCKED
 *      ├──→ ACHIEVED（终态）
 *      └──→ ABANDONED（终态）
 * </pre>
 *
 * <p>与 solon-ai Goal 的六态相比，v1 不做自动预算/轮次熔断——
 * 只保留用户/模型可解释的 5 个状态；BUDGET/ITERATION 限流留给后台调度层。
 */
public enum GoalStatus {
    /** 进行中：目标仍是当前会话的主线。 */
    PURSUING,
    /** 已暂停：保留目标与进度，不主动推进；可恢复。 */
    PAUSED,
    /** 受阻：等待外部条件/用户决策；可恢复。 */
    BLOCKED,
    /** 已达成（终态）：只能清除。 */
    ACHIEVED,
    /** 已放弃（终态）：只能清除。 */
    ABANDONED;

    public boolean isPursuing() { return this == PURSUING; }
    public boolean isTerminal() { return this == ACHIEVED || this == ABANDONED; }
    public boolean isResumable() { return this == PAUSED || this == BLOCKED; }

    /** 状态只能从 active 的 PURSUING 进入终态；PAUSED/BLOCKED 先恢复。 */
    public boolean canTransitionTo(GoalStatus next) {
        if (next == null || next == this) return true;
        return switch (this) {
            case PURSUING -> next == PAUSED || next == BLOCKED
                || next == ACHIEVED || next == ABANDONED;
            case PAUSED, BLOCKED -> next == PURSUING || next == ABANDONED;
            case ACHIEVED, ABANDONED -> false;
        };
    }

    public String wire() { return name().toLowerCase(Locale.ROOT); }

    /** 解析（大小写不敏感）；未知返回 null。 */
    public static GoalStatus parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return valueOf(raw.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
