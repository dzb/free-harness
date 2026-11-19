package com.jujin.harness.market.collector;

/**
 * 用户主动数据请求信号（docs/first-run.md §6「让路」）。
 *
 * <p>后台全量补数在每个代码前检查本信号：用户最近触发过 ensure_data /
 * request_collection（或采集器正在跑）时暂停，静默后继续——避免后台批量与
 * 用户按需请求抢同一上游配额。
 */
public final class UserActivitySignal {

    private volatile long lastActivityMs;

    public void touch() {
        lastActivityMs = System.currentTimeMillis();
    }

    public long lastActivityMs() {
        return lastActivityMs;
    }

    public boolean activeWithin(long windowMs) {
        return System.currentTimeMillis() - lastActivityMs < windowMs;
    }
}
