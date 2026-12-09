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
        var svc = new BacktestRunService(null, null, null, null,
            new com.jujin.harness.backtest.plugin.StrategyPluginRegistry(() -> java.util.List.of()),
            runStore, null, null, 5);
        try {
            // 不在 submit 的虚拟线程起跑窗口里碰运气：直接放一个 queued job，
            // 取消后再调用 runJob，钉住“cancelled 终态不被 running 回写”的 H3 契约。
            @SuppressWarnings("unchecked")
            var jobs = (java.util.Map<String, BacktestRunService.Job>)
                field(svc, "jobs");
            String id = "bt-cancel-test";
            jobs.put(id, new BacktestRunService.Job(id, "momentum", "2025-01-01",
                "2025-06-01", 1_000_000, "queued",
                java.time.Instant.now().toString(), null, null, null));

            assertTrue(svc.cancel(id), "queued job 必须可取消");
            assertEquals("cancelled", svc.get(id).orElseThrow().status());

            // runJob 的入口检查必须在拿 BacktestGuard / 调用引擎前短路。
            var runJob = BacktestRunService.class.getDeclaredMethod(
                "runJob", String.class, Map.class);
            runJob.setAccessible(true);
            runJob.invoke(svc, id, Map.of("strategy", "momentum"));

            assertEquals("cancelled", svc.get(id).orElseThrow().status(),
                "cancelled 终态被 runJob 复活（H3 回归）");
        } finally {
            db.close();
        }
    }

    private static Object field(Object target, String name) throws Exception {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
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
                new com.jujin.harness.backtest.plugin.StrategyPluginRegistry(() -> java.util.List.of()), runStore, null, null, 5);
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
