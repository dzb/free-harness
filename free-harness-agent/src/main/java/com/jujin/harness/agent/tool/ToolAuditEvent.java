package com.jujin.harness.agent.tool;

/**
 * 工具调用审计事件（D2c-1，纯内存 seam；不落盘、不含参数/结果正文）。
 *
 * @param argsFingerprint {@code ApprovalScope.fingerprint(tool,args)}（不可逆）
 * @param reason 策略原因 / errorKind，绝不放结果正文
 */
public record ToolAuditEvent(
    String auditId,
    long timestamp,
    String sessionId,
    String tool,
    String argsFingerprint,
    ToolDef.ResourceClass resourceClass,
    ToolDef.SideEffect sideEffect,
    Status status,
    String errorKind,
    long elapsedMs,
    int outputChars,
    boolean degraded,
    boolean legacy,
    String reason
) {

    public enum Status { DENIED, APPROVAL_REQUIRED, RESOURCE_BUSY, OK, FAILED, TIMEOUT, CANCELLED }
}
