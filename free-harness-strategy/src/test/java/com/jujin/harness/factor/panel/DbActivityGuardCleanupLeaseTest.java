package com.jujin.harness.factor.panel;

import com.jujin.harness.kernel.DbActivityGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** E5c-2 清理租约：DbActivityGuard.beginCleanup/endCleanup 互斥语义。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DbActivityGuardCleanupLeaseTest {

    @Test
    void cleanupLeaseMutexAndRecoverySemantics() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        java.util.concurrent.Future<Boolean> pendingFuture = null;
        try {
            assertFalse(DbActivityGuard.isRunning());
            assertFalse(DbActivityGuard.isCollecting());
            assertFalse(DbActivityGuard.isBacktestPending());
            assertFalse(DbActivityGuard.isCleaning());

            // beginCleanup 成功：cleaning=true 且不伪装 running；期间其它入口全部拒绝。
            assertTrue(DbActivityGuard.beginCleanup());
            try {
                assertTrue(DbActivityGuard.isCleaning());
                assertFalse(DbActivityGuard.isRunning(), "cleanup 租约不得伪装回测 running");
                assertFalse(DbActivityGuard.beginCleanup(), "已有 cleaning 时再次 begin 必须 false");
                assertFalse(DbActivityGuard.begin(), "cleaning 期间 begin 必须 false");
                assertFalse(DbActivityGuard.beginCollection(),
                    "cleaning 期间 beginCollection 必须 false");
                // 未获取的 end/endCollection 不得破坏 cleaning 状态。
                DbActivityGuard.end();
                DbActivityGuard.endCollection();
                assertTrue(DbActivityGuard.isCleaning());
            } finally {
                DbActivityGuard.endCleanup();
            }
            assertFalse(DbActivityGuard.isCleaning());

            // 重复/未获取 endCleanup 不破坏状态，之后可恢复领取。
            DbActivityGuard.endCleanup();
            DbActivityGuard.endCleanup();
            assertFalse(DbActivityGuard.isCleaning());
            assertFalse(DbActivityGuard.isRunning());

            // running 时 beginCleanup false；未持有的 endCleanup 不影响 running。
            assertTrue(DbActivityGuard.begin());
            try {
                assertTrue(DbActivityGuard.isRunning());
                assertFalse(DbActivityGuard.beginCleanup(), "running 时 beginCleanup 必须 false");
                DbActivityGuard.endCleanup();
                assertTrue(DbActivityGuard.isRunning());
            } finally {
                DbActivityGuard.end();
            }
            assertFalse(DbActivityGuard.isRunning());

            // collecting 时 beginCleanup false。
            assertTrue(DbActivityGuard.beginCollection());
            try {
                assertFalse(DbActivityGuard.beginCleanup(),
                    "collecting 时 beginCleanup 必须 false");
            } finally {
                DbActivityGuard.endCollection();
            }
            assertFalse(DbActivityGuard.isCollecting());

            // backtestPending 时 beginCleanup false。
            assertTrue(DbActivityGuard.beginCollection());
            pendingFuture = pool.submit(() ->
                DbActivityGuard.beginAfterCollection(Duration.ofMillis(100)));
            long end = System.currentTimeMillis() + 2_000;
            while (System.currentTimeMillis() < end && !DbActivityGuard.isBacktestPending()) {
                Thread.sleep(5);
            }
            assertTrue(DbActivityGuard.isBacktestPending(), "应处于等待采集的 pending 态");
            assertFalse(DbActivityGuard.beginCleanup(),
                "backtestPending 时 beginCleanup 必须 false");
            assertEquals(Boolean.FALSE, pendingFuture.get(5, TimeUnit.SECONDS),
                "采集占用下等待超时应返回 false");
            assertFalse(DbActivityGuard.isBacktestPending(), "结束后 pending 应清除");
            DbActivityGuard.endCollection();

            // 恢复：结束全部后可正常领取 running/cleaning。
            assertTrue(DbActivityGuard.begin());
            DbActivityGuard.end();
            assertFalse(DbActivityGuard.isRunning());
            assertTrue(DbActivityGuard.beginCleanup());
            assertTrue(DbActivityGuard.isCleaning());
            DbActivityGuard.endCleanup();
            assertFalse(DbActivityGuard.isCleaning());
        } finally {
            DbActivityGuard.endCollection();
            pool.shutdownNow();
            if (pendingFuture != null && !pendingFuture.isDone()) {
                try { pendingFuture.get(2, TimeUnit.SECONDS); }
                catch (Exception ignored) { }
            }
            DbActivityGuard.endCleanup();
            DbActivityGuard.end();
        }
    }
}
