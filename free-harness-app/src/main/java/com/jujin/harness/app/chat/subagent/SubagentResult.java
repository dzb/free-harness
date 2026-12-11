package com.jujin.harness.app.chat.subagent;

import java.util.List;

/**
 * 子代理一次同步委托的结果。
 *
 * @param answer 子代理结论（失败/取消时可为空串）
 * @param status SUCCESS / FAILED / CANCELLED / TIMEOUT
 * @param turns  子代理消耗的轮次
 * @param tools  子代理用过的工具名
 * @param error  失败/取消原因
 */
public record SubagentResult(String answer, Status status, int turns, List<String> tools,
                             String error) {

    public enum Status { SUCCESS, FAILED, CANCELLED, TIMEOUT }

    public SubagentResult {
        answer = answer == null ? "" : answer;
        tools = tools == null ? List.of() : List.copyOf(tools);
        error = error == null ? "" : error;
        if (status == null) throw new IllegalArgumentException("status is required");
        if (turns < 0) throw new IllegalArgumentException("turns must be >= 0");
    }

    public static SubagentResult success(String answer, int turns, List<String> tools) {
        return new SubagentResult(answer, Status.SUCCESS, turns, tools, "");
    }

    public static SubagentResult failure(String error) {
        return new SubagentResult("", Status.FAILED, 0, List.of(), error);
    }

    public static SubagentResult cancelled(String reason) {
        return new SubagentResult("", Status.CANCELLED, 0, List.of(), reason);
    }

    public static SubagentResult timeout(String reason) {
        return new SubagentResult("", Status.TIMEOUT, 0, List.of(), reason);
    }

    public boolean ok() {
        return status == Status.SUCCESS;
    }

    /** 状态的小写 wire 名（工具 JSON/日志）。 */
    public String wireStatus() {
        return status.name().toLowerCase(java.util.Locale.ROOT);
    }
}
