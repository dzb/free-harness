package com.jujin.harness.factor.run;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.dsl.FactorDataProvider;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.testutil.TestFsSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E4 因子运行状态持久化契约（预期红）：status 跨实例重启可读、取消/失败持久化、
 * RUNNING/QUEUED 重启标记 FAILED、状态文件 valuesRoot/status/{runId}.json 0600。
 */
class FactorRunStatusPersistenceContractTest {

    @TempDir
    Path dir;

    private static final String D1 = "2026-12-01";
    private static final String D2 = "2026-12-02";
    private static final String REF = "custom:rf@1";
    private static final String SRC = "factor rf { value: close; }";

    private static final class Fake implements FactorDataProvider {
        final List<String> codes = new ArrayList<>();
        final List<String> dates;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch gate;
        final AtomicInteger calls = new AtomicInteger();

        Fake(boolean block) { this(block, 2); }

        Fake(boolean block, int dateCount) {
            for (int i = 0; i < 25; i++) codes.add("c" + i);
            var ds = new ArrayList<String>();
            for (int i = 0; i < dateCount; i++) {
                ds.add(java.time.LocalDate.parse(D1).plusDays(i).toString());
            }
            dates = List.copyOf(ds);
            gate = new CountDownLatch(block ? 1 : 0);
        }

        @Override public void beginRange(String start, String end) {}
        @Override public List<String> tradingDates(String start, String end) {
            calls.incrementAndGet();
            if (gate.getCount() > 0) {
                entered.countDown();
                try { gate.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return dates;
        }
        @Override public List<String> universeCodes(int limit) {
            return codes.subList(0, Math.min(limit, codes.size()));
        }
        @Override public Double value(String code, String date, String field) {
            return "close".equals(field) ? (double) codes.indexOf(code) : null;
        }
        @Override public String category(String code, String date, String field) { return null; }
        @Override public List<Double> series(String code, String date, String field, int n) {
            return List.of();
        }
    }

    /** 直接抛错制造 FAILED（E5a 起 300 交易日已合法）。 */
    private static final class Failing implements FactorDataProvider {
        @Override public List<String> tradingDates(String start, String end) {
            throw new IllegalStateException("provider 故意失败");
        }
        @Override public List<String> universeCodes(int limit) { return List.of("c0", "c1"); }
        @Override public Double value(String code, String date, String field) { return null; }
        @Override public String category(String code, String date, String field) { return null; }
        @Override public List<Double> series(String code, String date, String field, int n) {
            return List.of();
        }
    }

    private FactorDslRegistry registry() {
        var r = new FactorDslRegistry(dir.resolve("reg"));
        assertTrue(r.createDraft("rf", "rf", "", SRC, List.of(), "u").ok());
        assertTrue(r.markValidated("rf", 1, "val").ok());
        return r;
    }

    private FactorRunRequest request() {
        return new FactorRunRequest(REF, D1, D2, "CN", Map.of(), List.of());
    }

    private DefaultFactorRunService service(FactorDslRegistry registry,
                                            FactorDataProvider provider, String sub) {
        return new DefaultFactorRunService(registry, provider, dir.resolve(sub));
    }

    private static FactorRunStatus awaitTerminal(FactorRunService svc, String runId) {
        long end = System.currentTimeMillis() + 10_000;
        FactorRunStatus last = null;
        while (System.currentTimeMillis() < end) {
            last = svc.status(runId);
            if (last != null && (last.state() == FactorRunState.COMPLETED
                || last.state() == FactorRunState.FAILED
                || last.state() == FactorRunState.CANCELLED)) return last;
            try { Thread.sleep(10); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); break;
            }
        }
        fail("运行未在超时内结束: " + last);
        return last;
    }

    private static Path statusFile(Path valuesRoot, String runId) {
        return valuesRoot.resolve("status").resolve(runId + ".json");
    }

    /** 等待状态终态落盘：内存状态先可见，持久化允许极短尾延迟。 */
    private static void awaitStatusFile(Path valuesRoot, String runId, FactorRunState state)
            throws Exception {
        long end = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < end) {
            Path file = statusFile(valuesRoot, runId);
            if (Files.isRegularFile(file)) {
                try {
                    var json = JsonUtils.parseObject(
                        Files.readString(file, StandardCharsets.UTF_8));
                    if (json != null && state.wire().equals(json.getString("state"))) {
                        assertStatusFile(valuesRoot, runId, state);
                        return;
                    }
                } catch (RuntimeException ignored) { }
            }
            Thread.sleep(10);
        }
        assertStatusFile(valuesRoot, runId, state);
    }

    private static void assertStatusFile(Path valuesRoot, String runId, FactorRunState state)
            throws Exception {
        Path file = statusFile(valuesRoot, runId);
        assertTrue(Files.isRegularFile(file), "状态文件应存在: " + file);
        var json = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
        assertNotNull(json, "状态文件必须是可解析 JSON");
        assertEquals(runId, json.getString("runId"));
        assertEquals(state.wire(), json.getString("state"));
        if (TestFsSupport.posixSupported()) {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file), "状态文件必须 0600: " + file);
        }
    }

    @Test
    void completedStatusAndValuesSurviveRestart() throws Exception {
        var registry = registry();
        var valuesRoot = dir.resolve("values");
        var svc = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        String runId = svc.submit(request());
        var original = awaitTerminal(svc, runId);
        assertEquals(FactorRunState.COMPLETED, original.state());
        var wantValues = svc.values(REF, D1);
        assertFalse(wantValues.isEmpty());

        awaitStatusFile(valuesRoot, runId, FactorRunState.COMPLETED);

        var restarted = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        var restored = restarted.status(runId);
        assertNotNull(restored, "重启后 status 不得丢失");
        assertEquals(original, restored, "重启后状态字段必须完整一致");
        assertEquals(original.runId(), restored.runId());
        assertEquals(original.factorRef(), restored.factorRef());
        assertEquals(original.progress(), restored.progress());
        assertEquals(original.rows(), restored.rows());
        assertEquals(original.dates(), restored.dates());
        assertEquals(original.coverage(), restored.coverage());
        assertEquals(original.error(), restored.error());
        assertEquals(original.startedAt(), restored.startedAt());
        assertEquals(original.finishedAt(), restored.finishedAt());
        assertEquals(wantValues, restarted.values(REF, D1));
        assertEquals(svc.valuesOf(runId, D1), restarted.valuesOf(runId, D1));
    }

    @Test
    void cancelledStatusPersistsEvenAfterValuesDirDeleted() throws Exception {
        var registry = registry();
        var valuesRoot = dir.resolve("values-cancel");
        var provider = new Fake(true);
        var svc = new DefaultFactorRunService(registry, provider, valuesRoot);
        String runId = svc.submit(request());
        assertTrue(provider.entered.await(5, TimeUnit.SECONDS));
        assertTrue(svc.cancel(runId));
        var original = awaitTerminal(svc, runId);
        assertEquals(FactorRunState.CANCELLED, original.state());
        assertFalse(Files.exists(valuesRoot.resolve(runId)), "取消应删除 values 目录");

        awaitStatusFile(valuesRoot, runId, FactorRunState.CANCELLED);

        var restarted = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        assertEquals(original, restarted.status(runId),
            "取消后 status 不得随 values 目录删除而丢失");
        assertTrue(restarted.values(REF, D1).isEmpty());
        assertTrue(restarted.valuesOf(runId, D1).isEmpty());
        // 释放测试 provider 并等待队列线程退出：否则后台任务最多阻塞 gate 的 10s，
        // 期间仍持面板共享租约，后续清理类测试会在 CI 上不稳定失败。
        provider.gate.countDown();
        svc.awaitIdle(2_000);
    }

    @Test
    void failedStatusPersistsWithError() {
        var registry = registry();
        var valuesRoot = dir.resolve("values-fail");
        var svc = new DefaultFactorRunService(registry, new Failing(), valuesRoot);
        String runId = svc.submit(request());
        var original = awaitTerminal(svc, runId);
        assertEquals(FactorRunState.FAILED, original.state());
        assertTrue(original.error().contains("故意失败"), original.error());
        assertFalse(Files.exists(valuesRoot.resolve(runId)), "失败应删除 values 目录");
        try {
            awaitStatusFile(valuesRoot, runId, FactorRunState.FAILED);
        } catch (Exception e) {
            fail(e);
        }

        var restarted = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        assertEquals(original, restarted.status(runId), "失败状态与 error 必须跨重启保留");
        assertTrue(restarted.values(REF, D1).isEmpty());
    }

    @Test
    void restartMarksRunningAndQueuedAsFailedInterrupted() throws Exception {
        var registry = registry();
        var valuesRoot = dir.resolve("values-interrupted");
        var provider = new Fake(true);
        var svc = new DefaultFactorRunService(registry, provider, valuesRoot);
        String running = svc.submit(request());
        assertTrue(provider.entered.await(5, TimeUnit.SECONDS));
        String queued = svc.submit(request());
        assertEquals(FactorRunState.RUNNING, svc.status(running).state());
        assertEquals(FactorRunState.QUEUED, svc.status(queued).state());
        assertStatusFile(valuesRoot, running, FactorRunState.RUNNING);
        assertStatusFile(valuesRoot, queued, FactorRunState.QUEUED);
        int callsBeforeRestart = provider.calls.get();

        var restarted = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        var restoredRunning = restarted.status(running);
        assertNotNull(restoredRunning, "重启后 RUNNING 状态不得丢失");
        assertEquals(FactorRunState.FAILED, restoredRunning.state(),
            "重启时仍 RUNNING 必须标 FAILED，不得继续显示 RUNNING");
        assertTrue(restoredRunning.error().toLowerCase().contains("interrupt")
                || restoredRunning.error().contains("中断"),
            "error 应说明中断: " + restoredRunning.error());

        var restoredQueued = restarted.status(queued);
        assertNotNull(restoredQueued, "重启后 QUEUED 状态不得丢失");
        assertEquals(FactorRunState.FAILED, restoredQueued.state(),
            "重启时仍 QUEUED 必须标 FAILED");
        assertTrue(restoredQueued.error().toLowerCase().contains("interrupt")
                || restoredQueued.error().contains("中断"),
            "error 应说明中断: " + restoredQueued.error());
        assertEquals(callsBeforeRestart, provider.calls.get(),
            "重启只读状态，不得恢复执行/再次调用 provider");

        provider.gate.countDown();
        svc.cancel(running);
        svc.cancel(queued);
        long end = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < end
            && (svc.status(running).state() == FactorRunState.RUNNING
                || svc.status(queued).state() == FactorRunState.QUEUED
                || svc.status(queued).state() == FactorRunState.RUNNING)) {
            Thread.sleep(10);
        }
        svc.awaitIdle(2_000);   // 等后台队列落盘并释放面板租约
    }

    @Test
    void statusWriteFailureNeverShowsCompleted() throws Exception {
        var registry = registry();
        var valuesRoot = dir.resolve("values-blocked-status");
        Files.createDirectories(valuesRoot);
        Files.writeString(valuesRoot.resolve("status"), "not-a-directory",
            StandardCharsets.UTF_8);
        var svc = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        FactorRunStatus status;
        try {
            String runId = svc.submit(request());
            status = awaitTerminal(svc, runId);
        } catch (RuntimeException e) {
            return;   // 契约允许 submit 直接失败
        }
        assertNotEquals(FactorRunState.COMPLETED, status.state(),
            "状态文件写不进去时 run 不得显示 COMPLETED: " + status);
        assertTrue(status.state() == FactorRunState.FAILED
                || status.state() == FactorRunState.CANCELLED,
            "应为 FAILED（或 submit 失败）: " + status);
    }

    @Test
    void interruptedRestartClearsValuesAndLatestPointer() throws Exception {
        var registry = registry();
        var valuesRoot = dir.resolve("values-interrupt-clean");
        var svc = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        String runId = svc.submit(request());
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, runId).state());
        awaitStatusFile(valuesRoot, runId, FactorRunState.COMPLETED);
        assertFalse(svc.values(REF, D1).isEmpty());
        Path pointer = valuesRoot.resolve("latest")
            .resolve(DefaultFactorRunService.hashRef(REF) + ".json");
        assertTrue(Files.isRegularFile(pointer), "完成 run 应有 latest 指针: " + pointer);

        // 人为把已持久化状态改回 RUNNING，模拟崩溃时状态未收尾。
        Path file = statusFile(valuesRoot, runId);
        var map = new java.util.LinkedHashMap<String, Object>(
            JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8)).toMap());
        map.put("state", "running");
        Files.writeString(file, JsonUtils.toJson(map) + "\n", StandardCharsets.UTF_8);

        var restarted = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        var status = restarted.status(runId);
        assertNotNull(status);
        assertEquals(FactorRunState.FAILED, status.state());
        assertTrue(status.error().toLowerCase().contains("interrupt")
            || status.error().contains("中断"), status.error());

        assertTrue(restarted.values(REF, D1).isEmpty(),
            "中断 run 的 values() 必须为空");
        assertTrue(restarted.valuesOf(runId, D1).isEmpty(),
            "中断 run 的 valuesOf() 必须为空");
        if (Files.isRegularFile(pointer)) {
            var p = JsonUtils.parseObject(Files.readString(pointer, StandardCharsets.UTF_8));
            assertNotEquals(runId, p.getString("runId"),
                "latest 指针不得继续指向中断 run");
        }
    }

    @Test
    void cancelConcurrentWithStatusReadersStaysCancelled() throws Exception {
        var registry = registry();
        var valuesRoot = dir.resolve("values-cancel-race");
        var provider = new Fake(true);
        var svc = new DefaultFactorRunService(registry, provider, valuesRoot);
        String runId = svc.submit(request());
        assertTrue(provider.entered.await(5, TimeUnit.SECONDS));

        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        var readers = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            for (int i = 0; i < 3; i++) {
                readers.submit(() -> {
                    while (!stop.get()) {
                        var s = svc.status(runId);
                        if (s != null && s.state() == FactorRunState.CANCELLED) {
                            // 取消后只允许终态
                        }
                    }
                });
            }
            Thread.sleep(50);
            assertTrue(svc.cancel(runId));
            for (int i = 0; i < 500; i++) {
                var s = svc.status(runId);
                assertNotNull(s);
                assertEquals(FactorRunState.CANCELLED, s.state(),
                    "取消后并发读取不得看到 RUNNING/回退: " + s);
            }
            stop.set(true);
        } finally {
            stop.set(true);
            readers.shutdownNow();
        }

        provider.gate.countDown();
        assertEquals(FactorRunState.CANCELLED, awaitTerminal(svc, runId).state());
        svc.awaitIdle(2_000);
        var persisted = JsonUtils.parseObject(Files.readString(
            statusFile(valuesRoot, runId), StandardCharsets.UTF_8));
        assertEquals("cancelled", persisted.getString("state"),
            "持久状态不得被完成流程回写成 RUNNING/COMPLETED");
        assertTrue(svc.values(REF, D1).isEmpty());
        assertTrue(svc.valuesOf(runId, D1).isEmpty());
    }

    @Test
    void completedValuesSurviveRestartAsBefore() throws Exception {
        // E2 已有能力回归：latest 指针与 valuesOf 文件读取不得被 E4 状态持久化破坏。
        var registry = registry();
        var valuesRoot = dir.resolve("values-regress");
        var svc = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        String runId = svc.submit(request());
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, runId).state());
        var want = svc.values(REF, D1);
        var restarted = new DefaultFactorRunService(registry, new Fake(false), valuesRoot);
        assertEquals(want, restarted.values(REF, D1));
        assertEquals(want, restarted.valuesOf(runId, D1));
    }
}
