package com.jujin.harness.factor.run;

import java.util.Map;

/** 因子全量运行服务（E2 契约骨架；实现留后续切片）。 */
public interface FactorRunService {

    String submit(FactorRunRequest request);

    FactorRunStatus status(String runId);

    boolean cancel(String runId);

    /** 某日截面：code → 因子值（0–100）。 */
    Map<String, Double> values(String factorRef, String date);
}
