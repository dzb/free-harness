package com.jujin.harness.market.spi;

import java.io.IOException;

/**
 * 源限流信号（HTTP 429 / 服务端频率超限）— 区别于源故障。
 *
 * <p>语义约定：限流是暂时的（退避后通常可恢复），且是客户端可以主动
 * 降低速率来适配的信号；源故障（5xx/网络错/解析失败）则可能持续。
 * {@code DataFeed} 据此区分：限流不触发适配器熔断计数，故障才计入。
 */
public class RateLimitedException extends IOException {

    public RateLimitedException(String message) {
        super(message);
    }
}
