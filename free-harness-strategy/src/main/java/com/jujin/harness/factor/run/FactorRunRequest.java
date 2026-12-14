package com.jujin.harness.factor.run;

import java.util.List;
import java.util.Map;

/** 因子运行请求（E2）：因子 ref、区间、universe、参数和可选代码。 */
public record FactorRunRequest(
    String factorRef,
    String start,
    String end,
    String universe,
    Map<String, Object> params,
    List<String> codes
) {
    public FactorRunRequest {
        params = params == null ? Map.of() : Map.copyOf(params);
        codes = codes == null ? List.of() : List.copyOf(codes);
    }
}
