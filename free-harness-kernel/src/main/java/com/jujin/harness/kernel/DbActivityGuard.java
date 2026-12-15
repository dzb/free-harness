package com.jujin.harness.kernel;

import java.time.Duration;

/**
 * 进程级 DB 重活动互斥 — 回测（含面板构建）与数据采集/事件同步/维度预热
 * 都会占用同一份 SQLite；Freeway Database 的跨线程事务守卫会让并发的读被拒
 * （`another thread holds an active transaction`）。
 *
 * <p>本类驻 kernel（market / backtest / app 都可见），是唯一的状态持有者；
 * `BacktestGuard` 保留为回测侧门面并委托到这里。
 *
 * <p>互斥关系：
 * <ul>
 *   <li>回测（{@link #begin()}）与采集（{@link #beginCollection()}）互斥</li>
 *   <li>回测等待采集时标记 {@link #isBacktestPending()}，后续采集/预热让路（回测优先）</li>
 *   <li>并发回测仍由调用方 fast-fail 拒绝，本类不排队回测</li>
 * </ul>
 */
public final class DbActivityGuard {

    private DbActivityGuard() {}

    private static final Object LOCK = new Object();
    private static boolean running;         // 回测/面板构建
    private static boolean collecting;      // 采集/事件同步/维度预热
    private static boolean backtestPending; // 有回测在等采集结束 → 采集让路
    private static boolean cleaning;        // 独立清理租约（自定义面板清理等）；不伪装回测运行

    /** 领取回测执行权；false = 已有回测/采集在跑。 */
    public static boolean begin() {
        synchronized (LOCK) {
            if (running || collecting || cleaning) return false;
            running = true;
            return true;
        }
    }

    /**
     * 等待采集结束后领取回测执行权；超时返回 false。
     * 等待期间标记 backtestPending，采集/预热会让路。
     */
    public static boolean beginAfterCollection(Duration timeout) {
        markBacktestPending();
        try {
            long deadline = deadline(timeout);
            while (isCollecting() || isCleaning()) {
                if (System.nanoTime() >= deadline) return false;
                if (!sleep()) return false;
            }
            return begin();
        } finally {
            clearBacktestPending();
        }
    }

    public static void end() {
        synchronized (LOCK) { running = false; }
    }

    public static boolean isRunning() {
        synchronized (LOCK) { return running; }
    }

    /** 领取采集/事件同步执行权；false = 已有回测/另一采集在跑，或回测正在等待。 */
    public static boolean beginCollection() {
        synchronized (LOCK) {
            if (running || collecting || backtestPending || cleaning) return false;
            collecting = true;
            debug("collection acquired");
            return true;
        }
    }

    /** 等待回测结束后领取采集执行权；超时或回测等待中返回 false（回测优先）。 */
    public static boolean beginCollection(Duration timeout) {
        long deadline = deadline(timeout);
        while (true) {
            if (beginCollection()) return true;
            if (isBacktestPending()) return false;
            if (System.nanoTime() >= deadline) return false;
            if (!sleep()) return false;
        }
    }

    public static void endCollection() {
        synchronized (LOCK) { collecting = false; debug("collection released"); }
    }

    public static boolean isCollecting() {
        synchronized (LOCK) { return collecting; }
    }

    public static boolean isBacktestPending() {
        synchronized (LOCK) { return backtestPending; }
    }

    /** 领取独立清理执行权；false = 回测/采集/待回测/另一清理占用中。 */
    public static boolean beginCleanup() {
        synchronized (LOCK) {
            if (running || collecting || backtestPending || cleaning) return false;
            cleaning = true;
            return true;
        }
    }

    public static void endCleanup() {
        synchronized (LOCK) { cleaning = false; }
    }

    public static boolean isCleaning() {
        synchronized (LOCK) { return cleaning; }
    }

    /** 等待回测空闲（采集侧用）；false = 超时/中断。 */
    public static boolean awaitBacktestIdle(Duration timeout) {
        long deadline = deadline(timeout);
        while (isRunning()) {
            if (System.nanoTime() >= deadline) return false;
            if (!sleep()) return false;
        }
        return true;
    }

    /** 等待采集空闲（回测侧用）；false = 超时/中断。 */
    public static boolean awaitCollectionIdle(Duration timeout) {
        long deadline = deadline(timeout);
        while (isCollecting()) {
            if (System.nanoTime() >= deadline) return false;
            if (!sleep()) return false;
        }
        return true;
    }

    private static void markBacktestPending() {
        synchronized (LOCK) { backtestPending = true; }
    }

    private static void clearBacktestPending() {
        synchronized (LOCK) { backtestPending = false; }
    }

    private static void debug(String msg) {
        if (Boolean.getBoolean("dbactivity.debug")) {
            System.err.println("[DbActivityGuard] " + msg + " thread="
                + Thread.currentThread().getName());
        }
    }

    private static long deadline(Duration timeout) {
        long nanos = timeout == null ? 0 : Math.max(0, timeout.toNanos());
        return System.nanoTime() + nanos;
    }

    private static boolean sleep() {
        try {
            Thread.sleep(250);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
