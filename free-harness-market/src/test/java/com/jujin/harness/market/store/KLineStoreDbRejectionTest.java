package com.jujin.harness.market.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.db.DbContention;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨线程事务拒绝的<b>可识别性</b>（2026-11-23 P0）：
 * 旧实现 query 抛 IllegalStateException、queryHistory 吞成空列表 —— 批处理区分不了
 * "没数据"与"被拒"。现在前者抛 {@link DbContention.DbRejectedException}，后者有严格版
 * {@code queryHistoryStrict}，且都计入 {@link DbContention#count()}。
 */
class KLineStoreDbRejectionTest {

    @TempDir
    Path dir;

    private Database shared;
    private KLineStore kline;
    private FundamentalsStore fundamentals;

    @AfterEach
    void teardown() {
        if (shared != null) try { shared.close(); } catch (Exception ignored) { }
        System.clearProperty("harness.data.dir");
        System.clearProperty("harness.home");
    }

    private void sandbox() throws Exception {
        System.setProperty("harness.data.dir", dir.resolve("app").toString());
        System.setProperty("harness.home", dir.resolve("data").toString());
        Files.createDirectories(DataLayout.dataDir());
        shared = Database.create(PoolConfig.defaults(
            DataLayout.sqliteUrl(DataLayout.marketDb()), "sa", ""));
        var factors = new AdjustmentFactorStore(shared);
        kline = new KLineStore(shared, factors);
        fundamentals = new FundamentalsStore(shared);
    }

    /** 在另一线程持写事务期间调用共享池（复现采集/评分抢库）。 */
    private Thread holdForeignTransaction() throws Exception {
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
        holder.setName("holder");
        releaseLatch = release;
        return holder;
    }

    private CountDownLatch releaseLatch;

    private void release(Thread holder) throws Exception {
        if (releaseLatch != null) releaseLatch.countDown();
        holder.join(10_000);
    }

    @Test
    void klineQueryRejectedIsTypedAndCounted() throws Exception {
        sandbox();
        long before = DbContention.count();
        var holder = holdForeignTransaction();
        try {
            var e = assertThrows(DbContention.DbRejectedException.class,
                () -> kline.query("600519", Market.CN, KLineStore.Period.DAILY,
                    LocalDate.now().minusDays(30), LocalDate.now()));
            assertTrue(e.getMessage().contains("600519"), e.getMessage());
            assertEquals(before + 1, DbContention.count(), "被拒查询必须计数");
        } finally {
            release(holder);
        }
    }

    @Test
    void fundamentalsStrictAndLooseBothSurfaceContention() throws Exception {
        sandbox();
        LocalDate asOf = LocalDate.now();
        long before = DbContention.count();
        var holder = holdForeignTransaction();
        try {
            assertThrows(DbContention.DbRejectedException.class,
                () -> fundamentals.queryHistoryStrict("600519", asOf, 90, 16),
                "严格版必须把被拒暴露出来");
            assertEquals(before + 1, DbContention.count());

            assertThrows(DbContention.DbRejectedException.class,
                () -> fundamentals.queryHistory("600519", asOf, 90, 16),
                "宽松版也不得把事务竞争吞成空列表");
            assertEquals(before + 2, DbContention.count(), "宽松版同样记账（不能无声）");
        } finally {
            release(holder);
        }
    }

    @Test
    void cleanQueriesDoNotCount() throws Exception {
        sandbox();
        long before = DbContention.count();
        var bars = kline.query("600519", Market.CN, KLineStore.Period.DAILY,
            LocalDate.now().minusDays(30), LocalDate.now());
        var fin = fundamentals.queryHistoryStrict("600519", LocalDate.now(), 90, 16);

        assertTrue(bars.isEmpty(), "空库返回空列表（不是异常）");
        assertTrue(fin.isEmpty());
        assertEquals(before, DbContention.count(), "正常查询不得计入被拒");
    }
}
