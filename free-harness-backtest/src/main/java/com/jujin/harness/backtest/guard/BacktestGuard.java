package com.jujin.harness.backtest.guard;

import com.jujin.harness.kernel.DbActivityGuard;

import java.time.Duration;

/**
 * 回测侧门面 — 状态与互斥逻辑统一驻 {@link DbActivityGuard}（kernel），
 * 采集/事件同步/维度预热与回测共用同一把锁。
 *
 * <p>历史（审计 2026-09 F-5）：回测路径经手多份进程级共享状态，并发双跑会互相污染，
 * 因此回测保持 single-flight；2026-11-25 起把“回测 ⇄ 采集”的 SQLite 竞争也纳入同一把锁
 * （采集线程持事务时回测查询会被 Freeway 拒绝）。
 */
public final class BacktestGuard {

    private BacktestGuard() {}

    /** 领取回测执行权；false = 已有回测或采集在跑。 */
    public static boolean begin() {
        return DbActivityGuard.begin();
    }

    /** 等待采集结束后领取回测执行权；超时返回 false。等待期间采集让路（回测优先）。 */
    public static boolean beginAfterCollection(Duration timeout) {
        return DbActivityGuard.beginAfterCollection(timeout);
    }

    public static void end() {
        DbActivityGuard.end();
    }

    public static boolean isRunning() {
        return DbActivityGuard.isRunning();
    }

    /** 领取采集/事件同步执行权；false = 已有回测/另一采集在跑，或回测正在等待。 */
    public static boolean beginCollection() {
        return DbActivityGuard.beginCollection();
    }

    /** 等待回测结束后领取采集执行权；超时或回测等待中返回 false（回测优先）。 */
    public static boolean beginCollection(Duration timeout) {
        return DbActivityGuard.beginCollection(timeout);
    }

    public static void endCollection() {
        DbActivityGuard.endCollection();
    }

    public static boolean isCollecting() {
        return DbActivityGuard.isCollecting();
    }

    public static boolean isBacktestPending() {
        return DbActivityGuard.isBacktestPending();
    }

    public static boolean awaitBacktestIdle(Duration timeout) {
        return DbActivityGuard.awaitBacktestIdle(timeout);
    }

    public static boolean awaitCollectionIdle(Duration timeout) {
        return DbActivityGuard.awaitCollectionIdle(timeout);
    }
}
