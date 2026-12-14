package com.jujin.harness.factor.run;

import java.util.Map;

/** 因子运行服务（E2）：异步提交、状态/取消、按 ref 或 runId 读取截面值。 */
public interface FactorRunService {

    String submit(FactorRunRequest request);

    FactorRunStatus status(String runId);

    boolean cancel(String runId);

    /** 某日截面：code → 因子值（0–100）；只读该 ref 最近一次 COMPLETED run。 */
    Map<String, Double> values(String factorRef, String date);

    /** 指定运行的某日截面（按 runId 隔离，不随新 run 覆盖）。 */
    Map<String, Double> valuesOf(String runId, String date);
}
