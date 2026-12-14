package com.jujin.harness.factor.run;

import java.util.List;

/** 因子运行持久化（E2 契约骨架；暂不实现）。 */
public interface FactorRunStore {

    void write(FactorRunStatus status);

    FactorRunStatus read(String runId);

    List<FactorRunStatus> latest(int limit);
}
