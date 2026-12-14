package com.jujin.harness.factor.run;

import java.util.List;

/** 因子运行状态持久化（默认 FileFactorRunStore）。 */
public interface FactorRunStore {

    /** @return false = 写入失败（调用方必须处理，不得伪装成功）。 */
    boolean write(FactorRunStatus status);

    FactorRunStatus read(String runId);

    List<FactorRunStatus> latest(int limit);
}
