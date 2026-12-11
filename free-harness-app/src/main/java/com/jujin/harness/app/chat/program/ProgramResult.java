package com.jujin.harness.app.chat.program;

/** 程序轮执行结果。 */
public record ProgramResult(Status status, String text, String error) {
    public enum Status { SUCCESS, SKIPPED, FAILED }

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

    public static ProgramResult failed(String error) {
        return new ProgramResult(Status.FAILED, "", error);
    }
}
