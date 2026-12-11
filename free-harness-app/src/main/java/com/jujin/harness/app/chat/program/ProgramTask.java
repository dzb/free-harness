package com.jujin.harness.app.chat.program;

import java.util.Map;

/**
 * 一个待执行的后台程序轮。
 *
 * @param taskId    会话内任务 id（同一会话同一 id 再次 schedule 视为替换；跨会话可复用）
 * @param sessionId 所属会话
 * @param source    任务来源
 * @param prompt    交给 AgentRunner 的任务提示
 * @param runAt     到期时间（epoch ms）
 * @param metadata  来源专用元数据（只读）
 */
public record ProgramTask(
    String taskId,
    String sessionId,
    ProgramSource source,
    String prompt,
    long runAt,
    Map<String, Object> metadata
) {
    public ProgramTask {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId is required");
        }
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required");
        }
        if (source == null) throw new IllegalArgumentException("source is required");
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("prompt is required");
        }
        if (runAt < 0) throw new IllegalArgumentException("runAt must be >= 0");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}
