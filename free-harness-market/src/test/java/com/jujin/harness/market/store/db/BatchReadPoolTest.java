package com.jujin.harness.market.store.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.KLineStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 评分私有池隔离（2026-11-23 P0）——"共享池持事务 + 评分池照常读"的真实并发形态。
 * 对照 #98（factor-sync）：同文件独立连接池（WAL + busy_timeout）不受 freeway 跨线程守卫影响。
 */
class BatchReadPoolTest {

    @TempDir
    Path dir;

    private BatchReadPool pool;
    private Database shared;

    @AfterEach
    void teardown() {
        if (pool != null) pool.close();
        if (shared != null) try { shared.close(); } catch (Exception ignored) { }
        System.clearProperty("harness.data.dir");
        System.clearProperty("harness.home");
    }

    @Test
    void readsSucceedWhileForeignThreadHoldsTransaction() throws Exception {
        System.setProperty("harness.data.dir", dir.resolve("app").toString());
        System.setProperty("harness.home", dir.resolve("data").toString());
        Files.createDirectories(DataLayout.dataDir());

        pool = new BatchReadPool();
        // 懒建：首次取 store 才开池
        assertFalse(pool.isOpen());
        var kline = pool.klineStore();
        assertTrue(pool.isOpen());

        // 采集形态：共享池在另一线程持写事务
        shared = Database.create(PoolConfig.defaults(
            DataLayout.sqliteUrl(DataLayout.marketDb()), "sa", ""));
        CountDownLatch inTxn = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var holder = Thread.ofVirtual().start(() -> {
            try {
                shared.transaction(() -> {
                    inTxn.countDown();
                    try { release.await(15, TimeUnit.SECONDS); } catch (Exception ignored) { }
                });
            } catch (Exception ignored) { }
        });
        assertTrue(inTxn.await(10, TimeUnit.SECONDS), "事务应已开启");

        long rejectedBefore = DbContention.count();
        try {
            var bars = kline.query("600519", Market.CN, KLineStore.Period.DAILY,
                LocalDate.now().minusDays(30), LocalDate.now());
            var fin = pool.fundamentalsStore().queryHistoryStrict("600519",
                LocalDate.now(), 90, 16);
            assertTrue(bars.isEmpty());
            assertTrue(fin.isEmpty());
            assertEquals(rejectedBefore, DbContention.count(),
                "私有池在他人事务期间必须照常读（不受 freeway 跨线程守卫影响）");
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    @Test
    void sharedStoresInjectedWithPoolReadDuringForeignTransaction() throws Exception {
        System.setProperty("harness.data.dir", dir.resolve("app").toString());
        System.setProperty("harness.home", dir.resolve("data").toString());
        Files.createDirectories(DataLayout.dataDir());
        pool = new BatchReadPool();
        shared = Database.create(PoolConfig.defaults(
            DataLayout.sqliteUrl(DataLayout.marketDb()), "sa", ""));
        var sharedKline = new KLineStore(shared,
            new com.jujin.harness.market.store.AdjustmentFactorStore(shared), pool);
        var sharedFundamentals = new com.jujin.harness.market.store.FundamentalsStore(shared, pool);
        var inTxn = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = Thread.ofVirtual().start(() -> {
            try {
                shared.transaction(() -> {
                    inTxn.countDown();
                    try { release.await(15, TimeUnit.SECONDS); } catch (Exception ignored) { }
                });
            } catch (Exception ignored) { }
        });
        assertTrue(inTxn.await(10, TimeUnit.SECONDS), "事务应已开启");
        try {
            assertTrue(sharedKline.query("600519", Market.CN, KLineStore.Period.DAILY,
                LocalDate.now().minusDays(30), LocalDate.now()).isEmpty());
            assertTrue(sharedFundamentals.queryHistoryStrict("600519", LocalDate.now(), 90, 16).isEmpty());
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    @Test
    void closeReleasesAndReopensLazily() throws Exception {
        System.setProperty("harness.data.dir", dir.resolve("app").toString());
        System.setProperty("harness.home", dir.resolve("data").toString());
        Files.createDirectories(DataLayout.dataDir());

        pool = new BatchReadPool();
        pool.klineStore();
        assertTrue(pool.isOpen());
        pool.close();
        assertFalse(pool.isOpen(), "停机必须释放私有池");
        pool.close(); // 幂等
        pool.klineStore();
        assertTrue(pool.isOpen(), "再次评分可重新懒建");
    }
}
