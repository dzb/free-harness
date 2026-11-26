package com.jujin.harness.market.minute;

import java.io.IOException;
import java.util.List;

/**
 * 分钟线数据源（当前只有腾讯 {@code mkline}）。
 *
 * <p>约定：
 * <ul>
 *   <li>返回空列表 = 源端正常响应但没有数据（未上市/停牌/北交所等），**不是失败**</li>
 *   <li>源端不可用（网络/风控/坏 JSON）→ 抛 {@link IOException}，调用方不得把失败当空数据</li>
 * </ul>
 */
@FunctionalInterface
public interface MinuteSource {

    List<MinuteBar> fetch(String code, MinutePeriod period, int count) throws IOException;
}
