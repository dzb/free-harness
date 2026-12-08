package com.jujin.harness.agent.approval;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次人工审批的完整裁决 —— 吸收自 solon-ai {@code HITLDecision} 的实体形状。
 *
 * <p>比旧的 {@code allow/deny} 布尔值多三件事：
 * <ul>
 *   <li>{@link #comment()}：拒绝理由/批准备注，会作为工具结果的一部分回给模型</li>
 *   <li>{@link #remember()}：本次会话内相同工具 + 完全相同的参数不再询问</li>
 *   <li>{@link #modifiedArgs()}：批准时修正参数（按键覆盖；未给出的键保留原值）</li>
 * </ul>
 *
 * <p>不可变；{@code modifiedArgs} 做防御性拷贝，避免审批后的参数被调用方继续修改。
 */
public record ApprovalDecision(ApprovalAction action, String comment, boolean remember,
                               Map<String, Object> modifiedArgs) {

    public ApprovalDecision {
        if (action == null) throw new IllegalArgumentException("审批动作不能为空");
        comment = comment == null ? "" : comment.strip();
        modifiedArgs = modifiedArgs == null || modifiedArgs.isEmpty()
            ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(modifiedArgs));
    }

    public static ApprovalDecision approve() {
        return new ApprovalDecision(ApprovalAction.APPROVE, "", false, Map.of());
    }

    public static ApprovalDecision approve(boolean remember) {
        return new ApprovalDecision(ApprovalAction.APPROVE, "", remember, Map.of());
    }

    public static ApprovalDecision reject(String comment) {
        return new ApprovalDecision(ApprovalAction.REJECT, comment, false, Map.of());
    }

    public static ApprovalDecision skip(String comment) {
        return new ApprovalDecision(ApprovalAction.SKIP, comment, false, Map.of());
    }

    public ApprovalDecision comment(String comment) {
        return new ApprovalDecision(action, comment, remember, modifiedArgs);
    }

    public ApprovalDecision remember(boolean remember) {
        return new ApprovalDecision(action, comment, remember, modifiedArgs);
    }

    public ApprovalDecision modifiedArgs(Map<String, Object> args) {
        return new ApprovalDecision(action, comment, remember, args);
    }

    public boolean approved() { return action == ApprovalAction.APPROVE; }
    public boolean rejected() { return action == ApprovalAction.REJECT; }
    public boolean skipped() { return action == ApprovalAction.SKIP; }

    /** 协议字符串解析（兼容旧的 allow/deny）。 */
    public static ApprovalDecision parse(String raw) {
        return new ApprovalDecision(ApprovalAction.parse(raw), "", false, Map.of());
    }
}
