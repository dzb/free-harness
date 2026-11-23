package com.jujin.harness.market.store.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 批量评分只读连接池（2026-11-23 P0）— market.db 的<b>私有</b>数据库实例。
 *
 * <p><b>为什么</b>：freeway 的 {@code Database} 拒绝跨线程调用（{@code ScopedValue}
 * 不跨线程传播）。采集线程持有 K 线写事务时，{@code batch_score} 线程读共享池的
 * 每次查询都被拒（实测 12209 次），而 {@code UniverseFilter.isLiquid} /
 * {@code FundamentalsStore.queryHistory} 把拒绝吞成"无数据" → 整批股票静默跳过、
 * 日志仍报 "0 failed"。根因与 #98（factor-sync）同源，做法照搬：
 * 评分路径用<b>同文件独立连接池</b>（WAL + busy_timeout），跨池并发由 SQLite 自身
 * 协调，不再触发 freeway 的跨线程守卫。
 *
 * <p>纪律：
 * <ul>
 *   <li><b>懒建</b>（首次评分才开连接；没跑过批量评分的进程零开销）；</li>
 *   <li>写路径不放宽：{@link KLineStore} 的写锁仍是共享静态 {@code DbWriteGate.LOCK}；
 *       本池只用于评分读（+因子表读）；</li>
 *   <li>容器停机由 {@code data.cache.shutdown} hook 调 {@link #close()} 释放。</li>
 * </ul>
 */
public final class BatchReadPool {

    private static final Logger LOG = LoggerFactory.getLogger(BatchReadPool.class);

    /** 建池尝试次数（采集事务通常毫秒级；建表 DDL 撞写事务时退避重试）。 */
    private static final int OPEN_ATTEMPTS = 5;
    private static final long OPEN_BACKOFF_MS = 1000L;

    /** 私有池面：评分路径只通过这些 store 读库。 */
    public record Stores(Database db, KLineStore kline, FundamentalsStore fundamentals) {}

    private volatile Stores stores;

    @Inject
    public BatchReadPool() {}

    /** 懒建私有连接池（同文件独立实例，WAL + busy_timeout）。 */
    public Stores stores() {
        Stores s = stores;
        if (s != null) return s;
        synchronized (this) {
            if (stores != null) return stores;
            RuntimeException last = null;
            for (int i = 0; i < OPEN_ATTEMPTS; i++) {
                try {
                    stores = open();
                    LOG.info("BatchReadPool: 评分私有连接池已建立（{}）", DataLayout.marketDb().getFileName());
                    return stores;
                } catch (RuntimeException e) {
                    last = e;
                    LOG.warn("BatchReadPool: 建池尝试 {}/{} 失败（{}）", i + 1, OPEN_ATTEMPTS,
                        e.getMessage());
                    if (i < OPEN_ATTEMPTS - 1 && !sleepBackoff()) break;
                }
            }
            throw last != null ? last : new IllegalStateException("BatchReadPool 建池失败");
        }
    }

    private static Stores open() {
        var file = DataLayout.marketDb();
        try {
            Files.createDirectories(file.getParent());
        } catch (Exception ignored) { }
        Database db = Database.create(PoolConfig.defaults(
            DataLayout.sqliteUrl(file), "sa", ""));
        try {
            var factors = new AdjustmentFactorStore(db);   // ensureTable（幂等 DDL）
            var kline = new KLineStore(db, factors);       // ensureTables（幂等 DDL）
            var fundamentals = new FundamentalsStore(db);  // ensureTable（幂等 DDL）
            return new Stores(db, kline, fundamentals);
        } catch (RuntimeException e) {
            try { db.close(); } catch (Exception ignored) { }
            throw e;
        }
    }

    /** 评分读 K 线（私有池）。 */
    public KLineStore klineStore() { return stores().kline(); }

    /** 评分读基本面（私有池）。 */
    public FundamentalsStore fundamentalsStore() { return stores().fundamentals(); }

    /** 该池是否已经建立（运维观测/测试用）。 */
    public boolean isOpen() { return stores != null; }

    /** 容器停机释放私有池（data.cache.shutdown hook）。 */
    public void close() {
        synchronized (this) {
            Stores s = stores;
            stores = null;
            if (s != null) {
                try { s.db().close(); } catch (Exception ignored) { }
            }
        }
    }

    private static boolean sleepBackoff() {
        try {
            TimeUnit.MILLISECONDS.sleep(OPEN_BACKOFF_MS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
