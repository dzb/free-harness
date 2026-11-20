package com.jujin.harness.market.collector;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.SqlException;
import com.jujin.harness.kernel.DataLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 因子同步私有池隔离（2026-11-20 缺陷修复钉子）。
 *
 * <p>缺陷（TUI 部署实测）：`DataCollector` 在 K 线写事务内 spawn
 * {@code factor-sync-*} 虚拟线程，线程读/写共享 `Database`（market.db 主池）
 * 时被 freeway 跨线程守卫拒绝——"Another thread holds an active transaction
 * on this Database"。主线程的 KLineStore 查询也被 factor-sync 事务反向拒绝
 * （双向碰撞）。单实例每次启动采集刷 ERROR，数据靠 raw 兜底自愈但日志污染。
 *
 * <p>修复：{@link AdjustmentFactorSyncService} 的全部 DB 面走<b>私有池</b>
 * （同文件独立连接，WAL + busy_timeout；写闸门仍经共享静态
 * {@code DbWriteGate.LOCK} 串行）。本测试用"共享池持事务 + 私有池读写"的
 * 真实并发形态钉住修复，并带一个反例控制证明测试本身能抓住旧缺陷。
 */
class AdjustmentFactorSyncIsolationTest {

    @TempDir
    Path dir;

    private Database shared;
    private AdjustmentFactorSyncService service;

    @AfterEach
    void teardown() {
        if (service != null) service.close();
        if (shared != null) try { shared.close(); } catch (Exception ignored) { }
        System.clearProperty("harness.app.dir");
        System.clearProperty("harness.data.dir");
    }

    private void sandbox() throws Exception {
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        Files.createDirectories(DataLayout.appDataDir());
    }

    @Test
    void privatePoolSurvivesForeignTransaction() throws Exception {
        sandbox();
        service = new AdjustmentFactorSyncService(
            new com.jujin.harness.market.client.TencentKLineClient(), null);
        String code = "600519";

        // 预置一条因子行 → syncFromRatioIfMissing 在 hasFactors 处短路，
        // 全程不触网、只走私有池
        service.storesForTest().factorStore().upsertFactors(code,
            com.jujin.harness.market.Market.CN,
            List.of(new com.jujin.harness.market.store.AdjustmentFactorStore.Factor(
                java.time.LocalDate.now(com.jujin.harness.market.TimeUtils.CN_ZONE),
                new java.math.BigDecimal("1.0"))));

        // 主采集线程形态：共享池持一个写事务（模拟 K 线入库事务）
        shared = Database.create(PoolConfig.defaults(
            DataLayout.sqliteUrl(DataLayout.marketDb()), "sa", ""));
        CountDownLatch inTxn = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> {
            try {
                shared.transaction(() -> {
                    inTxn.countDown();
                    try { release.await(15, TimeUnit.SECONDS); } catch (Exception ignored) { }
                });
            } catch (Exception ignored) { }
        });
        assertTrue(inTxn.await(10, TimeUnit.SECONDS), "事务应已开启");

        try {
            // factor-sync 线程形态：共享事务活跃期间走服务（私有池）——
            // 修复前（共享池）这里抛 SqlException "Another thread holds..."
            int n = service.syncFromRatioIfMissing(code);
            assertEquals(0, n, "已有因子行 → 短路返回 0（关键是无异常）");
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    /** 反例控制：同样的"共享池 + 他人持事务"形态（修复前的调用方式）必须被拒——证明上面的钉子真能抓住旧缺陷。 */
    @Test
    void sharedPoolForeignCallStillRejected() throws Exception {
        sandbox();
        shared = Database.create(PoolConfig.defaults(
            DataLayout.sqliteUrl(DataLayout.marketDb()), "sa", ""));
        shared.execute("CREATE TABLE IF NOT EXISTS probe(x INTEGER)");
        CountDownLatch inTxn = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> {
            try {
                shared.transaction(() -> {
                    inTxn.countDown();
                    try { release.await(15, TimeUnit.SECONDS); } catch (Exception ignored) { }
                });
            } catch (Exception ignored) { }
        });
        assertTrue(inTxn.await(10, TimeUnit.SECONDS), "事务应已开启");
        try {
            var e = assertThrows(SqlException.class,
                () -> shared.execute("SELECT count(*) FROM probe"));
            assertTrue(e.getMessage().contains("Another thread holds an active transaction"),
                "守卫拒绝文案必须仍在（freeway 行为回归时本测试会提示调整）: " + e.getMessage());
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }
}
