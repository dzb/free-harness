package com.jujin.harness.market.client;

/**
 * 腾讯 K 线三入口**同时不可用** —— 语义等同限流（不是"源端没有这段数据"）。
 *
 * <p>背景（2026-11-21 实机事故）：重启后启动补采，三个入口在 58s 内被腾讯逐个返回
 * HTTP 501 并各自冷却 120s。此后每只股票都立刻抛普通 {@link IllegalStateException}，
 * {@code DataCollector.catchUpLoop} 只查全局熔断 {@code isBlocked()}，看到没开就判
 * "非限流错误"直接放弃 —— 5533 只里 2468 只的数据永久停在昨天。
 *
 * <p>因此这里把"三入口都不可用"从普通失败里拆出来：调用方必须按<b>限流/暂时不可用</b>
 * 处理（等待重试），绝不能当成"该股无此段"推水位线或永久跳过。
 *
 * <p>消息文案与既有日志口径一致（{@code tencent kline 三入口均不可用: ...}）。
 */
public final class TencentHostsCoolingDownException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public TencentHostsCoolingDownException(String message) {
        super(message);
    }

    /** 恒 true：本异常只在三个入口都不可用时抛出，属于限流/暂时不可用一类。 */
    public boolean rateLimited() {
        return true;
    }
}
