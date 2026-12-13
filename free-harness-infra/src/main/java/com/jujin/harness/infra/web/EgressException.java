package com.jujin.harness.infra.web;

/** 出口策略拒绝（D2d-1）。 */
public final class EgressException extends Exception {

    public enum Reason { NOT_ALLOWLISTED, INVALID_URL }

    private final Reason reason;

    public EgressException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() { return reason; }
}
