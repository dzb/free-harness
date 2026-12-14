package com.jujin.harness.factor.run;

/** 因子运行状态（E2 契约骨架）。 */
public enum FactorRunState {
    QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED;

    public String wire() { return name().toLowerCase(java.util.Locale.ROOT); }
}
