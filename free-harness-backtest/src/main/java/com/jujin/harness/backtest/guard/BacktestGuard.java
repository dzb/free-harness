package com.jujin.harness.backtest.guard;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 回测进程级 single-flight — 同进程同时只允许一轮组合回测。
 *
 * <p>审计 2026-09（F-5）：回测路径经手多份进程级共享状态（{@link KLineCacheManager}
 * 静态缓存、{@link BacktestLog} 静态当前文件、{@link MarketDataAccess} 实现的
 * 实例级 snapshot 缓存）。并发双跑（HTTP 触发撞 scheduler run_backtest）会互相
 * 污染日志目标、驱逐彼此热数据、写撕裂评分缓存。个人平台无需并行回测 —
 * 撞车直接拒绝，换来以上所有共享状态天然一致。
 */
public final class BacktestGuard {

    private BacktestGuard() {}

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    /** 领取回测执行权；false = 已有回测在跑。 */
    public static boolean begin() {
        return RUNNING.compareAndSet(false, true);
    }

    public static void end() {
        RUNNING.set(false);
    }

    public static boolean isRunning() {
        return RUNNING.get();
    }
}
