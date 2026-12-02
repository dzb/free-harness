package com.jujin.harness.app.backtest;

import com.jujin.harness.backtest.guard.BacktestGuard;
import com.jujin.harness.market.store.BacktestRunRepository;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 轮次 3 H3：BacktestRunService cancelled 终态保护——queued 窗口内取消的
 * job 不得被 runJob 复活为 running/completed（此前取消按钮无效且状态被回写）。
 */
class BacktestRunServiceCancelTest {

    /**
     * BacktestGuard 是进程级 single-flight：job 的 finally 释放可能晚于状态落库，
     * 直接 retry submit 会撞上「回测已在运行中」（GH run 44426567582）。
     */
    private static void awaitGuardFree() throws InterruptedException {
        for (int i = 0; i < 300 && BacktestGuard.isRunning(); i++) {
            Thread.sleep(10);
        }
        assertFalse(BacktestGuard.isRunning(), "前置：BacktestGuard 未被释放");
    }

    @Test
    void cancelledJobIsNotRevived(@TempDir Path dir) throws Exception {
        var db = TestDbs.tempSqlite(dir);
        var runStore = new BacktestRunRepository(db);
        // engine/marketData/serializer/eventBus/registry 传 null——cancelled 路径
        // 在入口短路，不触碰任何依赖；未取消的 job 会快速 failed（NPE 捕获路径）
        var svc = new BacktestRunService(null, null, null, null,
            new com.jujin.harness.backtest.plugin.StrategyPluginRegistry(() -> java.util.List.of()), runStore, null, 5);
        try {
            // 竞态窗口（submit 与 cancel 之间虚拟线程可能已改 running）——重试至多 3 次
            for (int attempt = 0; attempt < 3; attempt++) {
                awaitGuardFree();
                var queued = svc.submit(Map.of("strategy", "momentum"));
                String id = queued.id();
                if (svc.cancel(id)) {
                    // 取消锁定——等可能已在跑的 runJob 线程结束（最多 5s），状态必须恒为 cancelled
                    Thread.sleep(300);
                    for (int i = 0; i < 10; i++) {
                        var j = svc.get(id).orElseThrow();
                        assertEquals("cancelled", j.status(),
                            "cancelled 终态被复活（H3 回归）");
                        Thread.sleep(200);
                    }
                    return;   // 成功锁定
                }
                // cancel 返回 false = 窗口错过（已 running）——重试
            }
            fail("3 次都错过 queued 窗口——虚拟线程过快，测试设计需调整");
        } finally {
            // Windows：@TempDir 删除前必须释放 SQLite 句柄
            db.close();
        }
    }

    /**
     * 回归（GH run 44360661420）：job 已不在 queued 状态时 cancel 必须返回 false，
     * 不得 NPE——此前用「computeIfPresent 返回非 null」判定成功，ref 未 set 就解引用。
     */
    @Test
    void cancelOnNonQueuedJobReturnsFalse(@TempDir Path dir) throws Exception {
        var db = TestDbs.tempSqlite(dir);
        try {
            var runStore = new BacktestRunRepository(db);
            var svc = new BacktestRunService(null, null, null, null,
                new com.jujin.harness.backtest.plugin.StrategyPluginRegistry(() -> java.util.List.of()), runStore, null, 5);
            awaitGuardFree();
            var job = svc.submit(Map.of("strategy", "momentum"));

            // null 依赖 → runJob 入口即失败；等它进入 failed 终态再取消
            String status = "queued";
            for (int i = 0; i < 200 && !"failed".equals(status); i++) {
                Thread.sleep(10);
                status = svc.get(job.id()).orElseThrow().status();
            }
            assertEquals("failed", status, "前置：job 应已进入 failed 终态");
            awaitGuardFree();   // 状态先落库、guard 在 finally 释放——等它，别留给下一个用例

            assertFalse(svc.cancel(job.id()), "非 queued 状态取消必须返回 false");
            assertFalse(svc.cancel(job.id()), "重复取消不得抛异常");
        } finally {
            db.close();
        }
    }
}
