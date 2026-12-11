package com.jujin.harness.app.chat;

import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4 补充契约（开发者 ChatRunCoordinatorTest 之外的边界）：
 * ThreadLocal 跨线程隔离/迟到 close、stop 与 RUNNING 队列、clearQueue 三分支、
 * enqueue 默认值/防御性拷贝/终态覆盖、steer 取消与边界、ChatAgent 公开方法委托不回归。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ChatRunCoordinatorPhase4Test {

    private static ChatRunCoordinator.QueuedMessage msg(String sessionId, String text) {
        return new ChatRunCoordinator.QueuedMessage(null, sessionId, "u1", "default",
            text, List.of(), 0L);
    }

    // ── 单飞 + ThreadLocal ──────────────────────────────────────────

    @Test
    void lateCloseDoesNotReleaseNewRun() {
        var c = new ChatRunCoordinator();
        var first = c.tryAcquire("s1");
        first.close();
        var second = c.tryAcquire("s1");
        assertNotNull(second);

        first.close();   // 迟到的旧 run close 不得清掉新占位
        assertSame(second, c.active("s1"), "close 只清自己");
        second.close();
    }

    @Test
    void concurrentTryAcquireHasSingleWinner() throws Exception {
        int threads = 8;
        var c = new ChatRunCoordinator();
        var start = new CountDownLatch(1);
        var attempted = new CountDownLatch(threads);
        var winners = new AtomicInteger();
        var runs = new ChatSessionRuns.ActiveRun[threads];
        var started = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            int idx = i;
            started[idx] = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    var run = c.tryAcquire("s1");
                    runs[idx] = run;
                    if (run != null) winners.incrementAndGet();
                    attempted.countDown();
                    if (run != null) {
                        try {
                            attempted.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                        run.close();
                    }
                } catch (InterruptedException ignored) {
                }
            });
        }
        start.countDown();
        assertTrue(attempted.await(10, TimeUnit.SECONDS));
        for (Thread thread : started) thread.join(10_000);
        assertEquals(1, winners.get(), "同一会话并发只允许一个赢家");
        long nonNull = java.util.Arrays.stream(runs).filter(java.util.Objects::nonNull).count();
        assertEquals(1, nonNull);
        assertNull(c.active("s1"), "赢家释放后无残留");
    }

    @Test
    void threadLocalIsolationAndClearCurrentSemantics() throws Exception {
        var c = new ChatRunCoordinator();
        var r1 = c.tryAcquire("s1");
        var r2 = c.tryAcquire("s2");
        assertNull(c.current(), "tryAcquire 不自动绑定当前线程");

        var firstSeen = new AtomicReference<ChatSessionRuns.ActiveRun>();
        var firstAfterClear = new AtomicReference<String>();
        var secondSeenBeforeSet = new AtomicReference<ChatSessionRuns.ActiveRun>();
        var secondSeenAfterSet = new AtomicReference<ChatSessionRuns.ActiveRun>();
        var firstReady = new CountDownLatch(1);
        var firstDone = new CountDownLatch(1);

        Thread t1 = Thread.ofVirtual().start(() -> {
            try {
                c.setCurrent(r1);
                firstSeen.set(c.current());
                firstReady.countDown();
                firstDone.await(5, TimeUnit.SECONDS);
                c.clearCurrent();
                firstAfterClear.set(c.current() == null ? "null" : "leaked");
            } catch (InterruptedException ignored) {
            }
        });
        assertTrue(firstReady.await(5, TimeUnit.SECONDS));

        Thread t2 = Thread.ofVirtual().start(() -> {
            secondSeenBeforeSet.set(c.current());
            c.setCurrent(r2);
            secondSeenAfterSet.set(c.current());
        });
        t2.join(5_000);
        firstDone.countDown();
        t1.join(5_000);

        assertSame(r1, firstSeen.get());
        assertEquals("null", firstAfterClear.get(), "clearCurrent 必须清空本线程");
        assertNull(secondSeenBeforeSet.get(), "其它线程不得看到线程 A 的 current");
        assertSame(r2, secondSeenAfterSet.get(), "各线程绑定各自的 run");
        assertSame(r1, c.active("s1"), "clearCurrent 不释放占位");
        assertSame(r2, c.active("s2"));
        r1.close();
        r2.close();
    }

    // ── stop / clearQueue 分支 ──────────────────────────────────────

    @Test
    void stopIdleAndBlankAreSafe() {
        var c = new ChatRunCoordinator();
        assertFalse(c.stop("s1"));
        assertFalse(c.stop(""));
        assertFalse(c.cancelQueued("s1"));
        assertFalse(c.cancelQueued(""));
        assertNull(c.queueStatus(""));
        assertFalse(c.clearQueue(""));
    }

    @Test
    void nullSessionIdIsTolerated() {
        var c = new ChatRunCoordinator();
        assertFalse(c.stop(null));
        assertFalse(c.stop(""));
        assertNull(c.queueStatus(null));
        assertNull(c.queueStatus(""));
        assertNull(c.claimQueued(null));
        assertNull(c.claimQueued(""));
        assertFalse(c.cancelQueued(null));
        assertFalse(c.cancelQueued(""));
        assertFalse(c.clearQueue(null));
        assertFalse(c.clearQueue(""));
        assertDoesNotThrow(() -> c.clearSessionQueue(null));
        assertDoesNotThrow(() -> c.clearSessionQueue(""));
        assertTrue(c.queueCancelled(null), "未知/null 队列 id 视为已取消");
    }

    @Test
    void stopCancelsRunningQueueEntryAndKeepsItVisible() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        assertTrue(c.enqueue(msg("s1", "执行中")).queued());
        assertNotNull(c.claimQueued("s1"));   // QUEUED → RUNNING

        assertTrue(c.stop("s1"));
        assertTrue(run.cancelled(), "RUNNING 队列对应的 run 必须停止");
        var status = c.queueStatus("s1");
        assertNotNull(status, "stop 不清除队列条目");
        assertEquals("cancelled", status.state());
        assertFalse(c.stop("s1"), "重复 stop 返回 false");

        // 再 clearQueue 走终态分支，条目真正移除。
        assertTrue(c.clearQueue("s1"));
        assertNull(c.queueStatus("s1"));
        run.close();
    }

    @Test
    void clearQueueQueuedIsTwoStage() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        var queued = c.enqueue(msg("s1", "待执行"));
        assertTrue(queued.queued());

        assertTrue(c.clearQueue("s1"));
        assertEquals("cancelled", c.queueStatus("s1").state(), "QUEUED 分支只取消不清除");
        assertTrue(c.queueCancelled(queued.queueId()));

        assertTrue(c.clearQueue("s1"), "第二次走终态分支清理");
        assertNull(c.queueStatus("s1"));
        run.close();
    }

    @Test
    void clearQueueTerminalFailedAndCancelledEntries() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");

        assertTrue(c.enqueue(msg("s1", "失败")).queued());
        var failed = c.claimQueued("s1");
        c.failQueued(failed.queueId(), "boom");
        assertTrue(c.clearQueue("s1"));
        assertNull(c.queueStatus("s1"), "FAILED 终态可清理");

        assertTrue(c.enqueue(msg("s1", "取消")).queued());
        assertTrue(c.cancelQueued("s1"));
        assertEquals("cancelled", c.queueStatus("s1").state());
        assertTrue(c.clearQueue("s1"));
        assertNull(c.queueStatus("s1"), "CANCELLED 终态可清理");
        run.close();
    }

    @Test
    void clearQueueRunningTwiceCancelsThenClears() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        assertTrue(c.enqueue(msg("s1", "执行中")).queued());
        c.claimQueued("s1");

        assertTrue(c.clearQueue("s1"));
        assertTrue(run.cancelled());
        assertEquals("cancelled", c.queueStatus("s1").state());

        assertTrue(c.clearQueue("s1"), "第二次清理终态条目");
        assertNull(c.queueStatus("s1"));
        run.close();
    }

    // ── enqueue 边界 ────────────────────────────────────────────────

    @Test
    void enqueueBoundaryAndValidationOrder() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");

        assertEquals("message_too_long", c.enqueue(msg("s1",
            "x".repeat(ChatRunCoordinator.MAX_QUEUE_CHARS + 1))).reason());
        assertEquals("empty_message", c.enqueue(msg("", "  ")).reason(),
            "先校验 message 再校验 session");
        assertEquals("no_active_run", c.enqueue(msg("", "hello")).reason());

        // 2,000 字符边界：strip 后恰好 2000 应受理。
        var boundary = c.enqueue(msg("s1", "  " + "x".repeat(ChatRunCoordinator.MAX_QUEUE_CHARS) + "  "));
        assertTrue(boundary.queued());
        var claimed = c.claimQueued("s1");
        assertEquals(ChatRunCoordinator.MAX_QUEUE_CHARS, claimed.message().length());
        run.close();
    }

    @Test
    void enqueueRejectsCancelledRun() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        assertTrue(c.stop("s1"));
        assertEquals("no_active_run", c.enqueue(msg("s1", "追加")).reason(),
            "已取消但尚未 close 的 run 不再受理排队");
        run.close();
    }

    @Test
    void enqueueCopiesAttachmentListDefensively() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        var attachments = new ArrayList<>(List.of("a-1"));
        assertTrue(c.enqueue(new ChatRunCoordinator.QueuedMessage(null, "s1", "u1", "default",
            "带附件", attachments, 0L)).queued());

        attachments.add("a-2");   // 调用方事后修改不得影响已入队消息

        var claimed = c.claimQueued("s1");
        assertEquals(List.of("a-1"), claimed.attachmentIds());
        assertThrows(UnsupportedOperationException.class,
            () -> claimed.attachmentIds().add("a-3"), "快照必须不可变");
        run.close();
    }

    @Test
    void enqueueReplacesTerminalEntry() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");

        var first = c.enqueue(msg("s1", "第一条"));
        c.claimQueued("s1");
        c.completeQueued(first.queueId());
        assertEquals("done", c.queueStatus("s1").state());

        var second = c.enqueue(msg("s1", "第二条"));
        assertTrue(second.queued(), "DONE 后允许覆盖");
        assertNotEquals(first.queueId(), second.queueId());

        c.claimQueued("s1");
        c.failQueued(second.queueId(), "boom");
        var third = c.enqueue(msg("s1", "第三条"));
        assertTrue(third.queued(), "FAILED 后允许覆盖");

        assertTrue(c.cancelQueued("s1"));
        var fourth = c.enqueue(msg("s1", "第四条"));
        assertTrue(fourth.queued(), "CANCELLED 后允许覆盖");
        run.close();
    }

    @Test
    void queueCancelledUnknownIdIsTrue() {
        var c = new ChatRunCoordinator();
        assertTrue(c.queueCancelled("q-missing"), "未知队列 id 视为已取消（entry==null）");
    }

    // ── steer 边界 ──────────────────────────────────────────────────

    @Test
    void steerAfterCancelRejectsAndClearsMailbox() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        run.markSteerable();
        assertTrue(c.steer("s1", "先看风险").steered());
        assertEquals(1, c.status("s1").pendingSteers());

        assertTrue(c.stop("s1"));
        assertEquals(0, c.status("s1").pendingSteers(), "取消清空邮箱");
        assertEquals("no_active_run", c.steer("s1", "再来一条").reason(),
            "已取消的 run 拒绝插话");
        run.close();
    }

    @Test
    void steerLengthBoundaryUsesTrimmedText() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        run.markSteerable();

        var atLimit = c.steer("s1", "  " + "x".repeat(ChatSessionRuns.MAX_STEER_CHARS) + "  ");
        assertTrue(atLimit.steered(), "strip 后恰好上限应受理");
        assertEquals(1, atLimit.queuedSteers());

        var over = c.steer("s1",
            "  " + "y".repeat(ChatSessionRuns.MAX_STEER_CHARS + 1) + "  ");
        assertEquals("message_too_long", over.reason());
        run.close();
    }

    @Test
    void steerMailboxesAreSessionScoped() {
        var c = new ChatRunCoordinator();
        var s1 = c.tryAcquire("s1");
        var s2 = c.tryAcquire("s2");
        s1.markSteerable();
        s2.markSteerable();

        assertTrue(c.steer("s1", "一").steered());
        assertTrue(c.steer("s1", "二").steered());
        assertEquals(2, c.status("s1").pendingSteers());
        assertEquals(0, c.status("s2").pendingSteers());
        assertEquals("no_active_run", c.steer("s3", "x").reason());
        s1.close();
        s2.close();
    }

    // ── ChatAgent 公开委托（idle 控制面）────────────────────────────

    @Test
    void chatAgentRunControlDelegatesWithoutRegression(@TempDir Path dir) throws Exception {
        List<String> managed = List.of(
            "harness.app.dir", "harness.data.dir", "harness.config.dir",
            "harness.runtime.dir", "harness.log.dir",
            "freeway.db.url", "freeway.db.username", "freeway.db.password",
            "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
            "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
            "freeway.scheduler.daily.skip", "LLM_API_KEY");
        Map<String, String> previous = new LinkedHashMap<>();
        for (String key : managed) previous.put(key, System.getProperty(key));

        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("freeway.data.firstboot.skip", "true");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.data.universe.autoseed", "false");
        System.setProperty("freeway.scheduler.daily.skip", "true");
        System.setProperty("LLM_API_KEY", "sk-test");

        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        com.jujin.freeway.boot.AppRuntime app = null;
        try {
            Path cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
            Files.createDirectories(cacheDir);
            Files.writeString(cacheDir.resolve("stocks.jsonl"),
                "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                    + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");

            app = com.jujin.freeway.boot.FreewayApp.create(
                    new com.jujin.harness.app.AppModule(),
                    new ChatModule(),
                    new com.jujin.harness.app.profile.ProfileModule(),
                    new com.jujin.harness.app.web.EventStreamModule(),
                    new DbModule(), new com.jujin.harness.market.DataModule(),
                    new com.jujin.harness.infra.InfraModule(),
                    new com.jujin.harness.app.diagnosis.DiagnosisModule(),
                    new com.jujin.harness.app.backtest.BacktestModule(),
                    new com.jujin.harness.app.portfolio.PortfolioModule(),
                    new com.jujin.harness.app.ops.OpsModule(),
                    new com.jujin.harness.app.scheduler.SchedulerModule(),
                    new FlowModule(), new HttpModule())
                .config(com.jujin.harness.app.AppConfigLoader.load(
                    com.jujin.harness.app.AgentApp.class.getClassLoader()))
                .autoDiscovery(false)
                .start();

            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            var chat = app.get(ChatAgent.class);
            String sid = chat.createSession("local", "default");
            assertNotNull(sid);

            var idle = chat.status(sid);
            assertFalse(idle.busy());
            assertFalse(idle.cancelRequested());
            assertEquals(0, idle.pendingHitl());
            assertEquals(0, idle.queuedSteers());
            assertNull(idle.activeRunId());
            assertEquals(0L, idle.startedAt());
            assertFalse(idle.occupied());
            assertTrue(idle.removable());

            assertFalse(chat.stop(sid), "空闲会话 stop=false");
            ChatRunCoordinator.SteerResult steer = chat.steer(sid, "补充");
            assertEquals("no_active_run", steer.reason());
            assertEquals("empty_message", chat.steer(sid, "  ").reason());
            assertEquals("missing_session", chat.steer("", "x").reason());

            ChatRunCoordinator.QueueResult enqueue =
                chat.enqueue("local", "hello", sid, null, "default");
            assertFalse(enqueue.queued());
            assertEquals("no_active_run", enqueue.reason());
            assertEquals("empty_message",
                chat.enqueue("local", " ", sid, null, "default").reason());

            assertNull(chat.queueStatus(sid));
            assertFalse(chat.cancelQueued(sid));
            assertFalse(chat.clearQueue(sid));
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            for (var entry : previous.entrySet()) {
                if (entry.getValue() == null) System.clearProperty(entry.getKey());
                else System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }
}
