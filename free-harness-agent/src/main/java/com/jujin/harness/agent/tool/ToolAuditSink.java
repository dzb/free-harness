package com.jujin.harness.agent.tool;

/** 工具审计出口；异常必须由调用方吞掉（不影响工具执行）。 */
@FunctionalInterface
public interface ToolAuditSink {

    ToolAuditSink NOOP = event -> { };

    void emit(ToolAuditEvent event);
}
