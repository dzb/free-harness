package com.jujin.harness.app.factor;

import java.util.Map;

/** 自定义因子筛选服务（E3 / E5c-1：读 PIT 面板 + params）。 */
public interface CustomScreenService {

    /**
     * @param params 可选参数覆盖（扁平或 per-ref；null/空=空 map）
     * @return null = profile 不存在；否则 {profileId,date,matched,rows,...}
     */
    Map<String, Object> screen(String profileId, String date, Double minScore, Integer limit,
                               Map<String, ?> params);

    /** 兼容 4 参：等价于 params=空 map。 */
    default Map<String, Object> screen(String profileId, String date, Double minScore,
                                       Integer limit) {
        return screen(profileId, date, minScore, limit, Map.of());
    }
}
