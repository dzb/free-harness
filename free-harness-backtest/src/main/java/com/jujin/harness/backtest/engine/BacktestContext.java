package com.jujin.harness.backtest.engine;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 回测运行态标记 — 回测期间禁止任何"补数/联网刷新"副作用。
 *
 * <p>为什么用进程级计数而不是 ThreadLocal：评分可能落到批量/虚拟线程，
 * ThreadLocal 传不过去；回测本身有 {@code BacktestGuard} 单飞，进程内同时
 * 最多一个回测，计数是安全的。嵌套 enter 也支持（计数配对 close）。
 */
public final class BacktestContext implements AutoCloseable {

    private static final AtomicInteger ACTIVE = new AtomicInteger();

    private BacktestContext() {}

    /** 当前是否处于回测运行期（任何线程都可见）。 */
    public static boolean offline() {
        return ACTIVE.get() > 0;
    }

    /** 进入回测期；close 退出（必须 try-with-resources）。 */
    public static BacktestContext enter() {
        ACTIVE.incrementAndGet();
        return new BacktestContext();
    }

    @Override
    public void close() {
        int v = ACTIVE.decrementAndGet();
        if (v < 0) {
            ACTIVE.set(0);
            throw new IllegalStateException("BacktestContext close 次数多于 enter");
        }
    }
}
