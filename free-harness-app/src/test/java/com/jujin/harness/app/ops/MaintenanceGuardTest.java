package com.jujin.harness.app.ops;

import com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 维护窗口护栏（审计 2026-11-18-R2 A1）——排他语义五钉：
 * lease 正常执行 / 维护中拒绝 / 排空等待在途归零 / 排空超时拒绝且系统复位 /
 * enter/exit 幂等。静态全局态——每条用例 finally 复位，不污染同 JVM 其他测试。
 */
class MaintenanceGuardTest {

    @AfterEach
    void reset() {
        MaintenanceGuard.exit();
        System.clearProperty("maintenance.drain.timeout.ms");
    }

    @Test
    void leaseExecutesAndReturns() throws Exception {
        assertEquals("ok", MaintenanceGuard.withLease("t", () -> "ok"));
        assertEquals(0, MaintenanceGuard.inFlight(), "lease 结束后在途计数归零");
        assertFalse(MaintenanceGuard.active());
    }

    @Test
    void withLeaseRejectedDuringMaintenance() {
        assertTrue(MaintenanceGuard.enter("测试"), "首次进入应成功");
        var rejected = assertThrows(MaintenanceRejectedException.class,
            () -> MaintenanceGuard.withLease("t", () -> "x"));
        assertTrue(rejected.getMessage().contains("测试"), "拒绝消息须带维护原因");
        assertEquals(0, MaintenanceGuard.inFlight(), "被拒单元不计入在途");
    }

    @Test
    void enterRejectsSecondConcurrentMaintenance() {
        assertTrue(MaintenanceGuard.enter("第一次"));
        assertFalse(MaintenanceGuard.enter("第二次"), "已有维护进行中 → false");
    }

    @Test
    void enterDrainsInFlightBeforeOpening() throws Exception {
        // 在途单元（另一线程持 lease 300ms）——enter 必须等它归零才开窗
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean leaseDone = new AtomicBoolean(false);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                MaintenanceGuard.withLease("在途回测", () -> {
                    started.countDown();
                    Thread.sleep(300);
                    return null;
                });
            } catch (Exception e) {
                throw new RuntimeException(e);
            } finally {
                leaseDone.set(true);
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS), "在途单元应先登记");
        assertTrue(MaintenanceGuard.enter("排空测试"), "排空完成后开窗");
        assertTrue(leaseDone.get(), "enter 返回时在途单元应已完成");
        worker.join(5000);
    }

    @Test
    void drainTimeoutRejectsAndResetsSystem() throws Exception {
        // 超时缩短到 200ms（sysprop 可覆盖——生产不设），在途单元故意不结束
        System.setProperty("maintenance.drain.timeout.ms", "200");
        CountDownLatch release = new CountDownLatch(1);
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                MaintenanceGuard.withLease("卡死单元", () -> {
                    release.await(10, TimeUnit.SECONDS);
                    return null;
                });
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        Thread.sleep(100);   // 让 worker 先登记在途
        var rejected = assertThrows(MaintenanceRejectedException.class,
            () -> MaintenanceGuard.enter("超时测试"));
        assertTrue(rejected.getMessage().contains("排空超时"), rejected.getMessage());
        // 关键复位：超时后系统必须回到可用态（非维护）——先放行在途单元再验证可再开窗
        assertFalse(MaintenanceGuard.active(), "超时拒绝后必须退出维护态");
        release.countDown();
        worker.join(5000);
        assertEquals(0, MaintenanceGuard.inFlight(), "放行后在途归零");
        assertTrue(MaintenanceGuard.enter("复位后可再进入"));
    }

    @Test
    void exitIsIdempotent() {
        assertTrue(MaintenanceGuard.enter("幂等测试"));
        MaintenanceGuard.exit();
        MaintenanceGuard.exit();   // 二次 exit 无害
        assertFalse(MaintenanceGuard.active());
    }

    @Test
    void leaseExceptionPropagatesAndStillReleases() {
        assertThrows(IllegalStateException.class,
            () -> MaintenanceGuard.withLease("t", () -> { throw new IllegalStateException("boom"); }));
        assertEquals(0, MaintenanceGuard.inFlight(), "异常路径也必须释放在途计数");
    }
}
