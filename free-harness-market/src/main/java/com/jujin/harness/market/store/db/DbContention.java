package com.jujin.harness.market.store.db;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DB 事务竞争的统一识别与计数（2026-11-23 P0）。
 *
 * <p><b>为什么需要</b>：freeway 的 {@code Database} 拒绝跨线程调用（{@code ScopedValue}
 * 不跨线程传播）——"Another thread holds an active transaction on this Database"。
 * 采集写入持事务期间，评分线程读同一共享池会被直接拒绝；旧代码在
 * {@code UniverseFilter.isLiquid} / {@code FundamentalsStore.queryHistory} 里把异常
 * 吞成"空数据"，于是一整批股票被静默跳过，日志却是 "0 failed"（实测 12209 次拒绝、
 * 四套策略只评出 43/188/64/81 只）。
 *
 * <p>本类只做两件事：
 * <ul>
 *   <li>{@link #matches} — 判断异常是否为事务竞争（跨线程守卫 / SQLite busy）；</li>
 *   <li>{@link #record}/{@link #count} — 进程级累计计数（批处理按"运行前后差值"报数）。</li>
 * </ul>
 *
 * <p>计数选择<b>进程级 AtomicLong 而非线程级</b>：评分与采集都在同一进程，差值口径
 * 就是"这段评分期间全进程被拒的查询数"，与事故日志的 12209 同量纲；股票级影响面由
 * 调用方另行精确计数（见 {@code BatchScoreEngine}）。
 */
public final class DbContention {

    private static final AtomicLong COUNT = new AtomicLong();

    private DbContention() {}

    /** 该异常（含 cause 链）是否由 DB 事务竞争引起。 */
    public static boolean matches(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m == null || m.isBlank()) continue;
            String s = m.toLowerCase(Locale.ROOT);
            // freeway 跨线程事务守卫 / SQLite 锁等待失败
            if (s.contains("active transaction")
                || s.contains("database is locked")
                || s.contains("sqlite_busy")) {
                return true;
            }
        }
        return false;
    }

    /** 记一次被拒查询。 */
    public static void record() {
        COUNT.incrementAndGet();
    }

    /**
     * 读路径不得把事务冲突吞成「无数据」：命中竞争时记数并抛专用异常，
     * 让调用方/HTTP 层显式返回可重试繁忙；普通异常由调用方原来的降级逻辑处理。
     */
    public static void rethrowIfContention(Throwable e, String what) {
        if (e instanceof DbRejectedException rejected) throw rejected;
        if (matches(e)) {
            record();
            throw new DbRejectedException(what, e);
        }
    }

    /** 累计被拒查询次数（差值口径见类注释）。 */
    public static long count() {
        return COUNT.get();
    }

    /**
     * 查询因事务竞争被拒（而不是"没有数据"）。
     *
     * <p>批处理据此把"被拒而跳过"与"数据不足而跳过"分开计数——后者是正常过滤，
     * 前者是结果残缺。
     */
    public static final class DbRejectedException extends IllegalStateException {
        public DbRejectedException(String what, Throwable cause) {
            super("DB 事务竞争，查询被拒: " + what, cause);
        }
    }
}
