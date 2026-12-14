package com.jujin.harness.factor.run;

/** 因子运行状态快照（E2 契约骨架）。 */
public record FactorRunStatus(
    String runId,
    String factorRef,
    FactorRunState state,
    double progress,
    long rows,
    int dates,
    double coverage,
    String error,
    long startedAt,
    long finishedAt
) {}
