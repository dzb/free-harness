package com.jujin.harness.app.chat.program;

/** 程序轮执行结果。 */
public record ProgramResult(Status status, String text, String error) {
    public enum Status { SUCCESS, SKIPPED, WAITING, FAILED, CANCELLED }

    public ProgramResult {
        if (status == null) throw new IllegalArgumentException("status is required");
        text = text == null ? "" : text;
        error = error == null ? "" : error;
    }

    public static ProgramResult success(String text) {
        return new ProgramResult(Status.SUCCESS, text, "");
    }

    public static ProgramResult skipped(String reason) {
        return new ProgramResult(Status.SKIPPED, "", reason);
    }

    /**
     * 等待人工处理（审批挂起/有未决审批卡）：本轮不算失败，但也不自动重试；
     * 由上层在用户处理后重新调度。
     */
    public static ProgramResult waiting(String reason) {
        return new ProgramResult(Status.WAITING, "", reason);
    }

    public static ProgramResult failed(String error) {
        return new ProgramResult(Status.FAILED, "", error);
    }

    /** 用户停止/会话删除等取消；调度器见到后停止本批，剩余任务留在 pending。 */
    public static ProgramResult cancelled(String reason) {
        return new ProgramResult(Status.CANCELLED, "", reason);
    }
}
