package com.jujin.harness.app.factor;

import java.util.Map;

/** 自定义因子筛选服务（E3）。 */
public interface CustomScreenService {

    /**
     * @return null = profile 不存在；否则 {profileId,date,matched,rows}
     */
    Map<String, Object> screen(String profileId, String date, Double minScore, Integer limit);
}
