package com.jujin.harness.factor.run;

import com.jujin.harness.factor.dsl.FactorDataProvider;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** DefaultFactorRunService 行为契约：严格校验、run 隔离、单线程队列、取消、持久化失败。 */
class FactorRunServiceContractTest {

    @TempDir
    Path dir;

    private static final String D1 = "2026-12-01";
    private static final String D2 = "2026-12-02";
    private static final String REF = "custom:rf@1";
    private static final String SRC = "factor rf { value: close; }";

    private static final class Fake implements FactorDataProvider {
        final List<String> codes = new ArrayList<>();
        final List<String> dates;
        final CountDownLatch gate;
        final CountDownLatch entered = new CountDownLatch(1);
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();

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

        @Override public List<String> tradingDates(String start, String end) {
            if (gate.getCount() > 0) {
                entered.countDown();
                try { gate.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            return dates;
        }
        @Override public List<String> universeCodes(int limit) {
            return codes.subList(0, Math.min(limit, codes.size()));
        }
        @Override public Double value(String code, String date, String field) {
            int n = active.incrementAndGet();
            maxActive.accumulateAndGet(n, Math::max);
            try {
                if ("close".equals(field)) {
                    if (code.equals("c0") && date.equals(D2)) return null;
                    return (double) codes.indexOf(code);
                }
                if ("volume".equals(field)) return 100.0 - codes.indexOf(code);
                return null;
            } finally {
                active.decrementAndGet();
            }
        }
        @Override public String category(String code, String date, String field) { return null; }
        @Override public List<Double> series(String code, String date, String field, int n) {
            return List.of();
        }
    }

    private FactorDslRegistry registry() {
        var r = new FactorDslRegistry(dir.resolve("reg"));
        assertTrue(r.createDraft("rf", "rf", "", SRC, List.of(), "u").ok());
        assertTrue(r.markValidated("rf", 1, "val").ok());
        assertTrue(r.createDraft("wf", "wf", "",
            "factor wf { params: { w: int = 3; } value: ts_mean(close, $w); }",
            List.of(), "u").ok());
        assertTrue(r.markValidated("wf", 1, "val").ok());
        assertTrue(r.createDraft("bf", "bf", "",
            "factor bf { params: { b: bool = false; } value: if($b, close, volume); }",
            List.of(), "u").ok());
        assertTrue(r.markValidated("bf", 1, "val").ok());
        return r;
    }

    private DefaultFactorRunService service(FactorDslRegistry registry, Fake provider) {
        return new DefaultFactorRunService(registry, provider, dir.resolve("values"));
    }

    private static FactorRunStatus awaitTerminal(FactorRunService svc, String runId) {
        long end = System.currentTimeMillis() + 8_000;
        FactorRunStatus last = null;
        while (System.currentTimeMillis() < end) {
            last = svc.status(runId);
            assertNotNull(last);
            if (last.state() == FactorRunState.COMPLETED
                || last.state() == FactorRunState.FAILED
                || last.state() == FactorRunState.CANCELLED) return last;
            try { Thread.sleep(10); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); break;
            }
        }
        fail("运行未在超时内结束: " + last);
        return last;
    }

    private FactorRunRequest request() {
        return new FactorRunRequest(REF, D1, D2, "CN", Map.of(), List.of());
    }

    @Test
    void strictValidationRejectsInsteadOfSilentTruncation() {
        var registry = registry();
        var svc = service(registry, new Fake(false));
        // 未知参数
        assertThrows(IllegalArgumentException.class, () -> svc.submit(
            new FactorRunRequest(REF, D1, D2, "CN", Map.of("nope", 1), List.of())));
        // 窗口 100000
        assertThrows(IllegalArgumentException.class, () -> svc.submit(
            new FactorRunRequest("custom:wf@1", D1, D2, "CN", Map.of("w", 100000), List.of())));
        // codes > 500：E5a 起合法，应分批跑完而不是拒绝
        var many = new ArrayList<String>();
        for (int i = 0; i < 501; i++) many.add("c" + i);
        String manyId = svc.submit(new FactorRunRequest(REF, D1, D2, "CN", Map.of(), many));
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, manyId).state());
        assertFalse(svc.valuesOf(manyId, D1).isEmpty());
        // end 未来仍属非法参数
        assertThrows(IllegalArgumentException.class,
            () -> svc.submit(new FactorRunRequest(REF, D1, "2099-01-01", "CN", Map.of(),
                List.of())));

        // 300 个交易日：E5a 起合法，应跑完而不是 FAILED/截断
        var longRun = new DefaultFactorRunService(registry, new Fake(false, 300),
            dir.resolve("values-long"));
        String id = longRun.submit(request());
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(longRun, id).state());
        assertEquals(300, longRun.status(id).dates());
        assertFalse(longRun.valuesOf(id, D1).isEmpty());
    }

    @Test
    void valuesOfIsolatesRunsAndValuesUsesLatestCompleted() throws Exception {
        var svc = service(registry(), new Fake(false));
        String a = svc.submit(new FactorRunRequest("custom:bf@1", D1, D2, "CN",
            Map.of("b", true), List.of()));
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, a).state());
        String b = svc.submit(new FactorRunRequest("custom:bf@1", D1, D2, "CN",
            Map.of("b", false), List.of()));
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, b).state());

        var va = svc.valuesOf(a, D1);
        var vb = svc.valuesOf(b, D1);
        assertFalse(va.isEmpty());
        assertFalse(vb.isEmpty());
        assertNotEquals(va, vb, "不同 params 的 run 截面必须独立");
        assertEquals(vb, svc.values("custom:bf@1", D1), "values(ref) = 最近完成 run");
        assertEquals(va, svc.valuesOf(a, D1), "旧 run 截面不得被新 run 覆盖");

        Path runA = dir.resolve("values").resolve(a).resolve(D1 + ".json");
        Path runB = dir.resolve("values").resolve(b).resolve(D1 + ".json");
        assertTrue(Files.isRegularFile(runA));
        assertTrue(Files.isRegularFile(runB));
        assertNotEquals(Files.readString(runA, StandardCharsets.UTF_8),
            Files.readString(runB, StandardCharsets.UTF_8));
    }

    @Test
    void concurrentSubmitsQueueAndProviderIsNotInterleaved() {
        var provider = new Fake(false);
        var svc = service(registry(), provider);
        String a = svc.submit(request());
        String b = svc.submit(request());
        assertNotEquals(a, b);
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, a).state());
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, b).state());
        assertEquals(1, provider.maxActive.get(), "单线程队列不得并发调用 provider");
    }

    @Test
    void cancelRunningDoesNotPublishValuesAndIsIdempotent() throws Exception {
        var provider = new Fake(true);
        var svc = service(registry(), provider);
        String runId = svc.submit(request());
        assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
        assertTrue(svc.cancel(runId));
        assertFalse(svc.cancel(runId), "终态 cancel 幂等");
        provider.gate.countDown();
        assertEquals(FactorRunState.CANCELLED, svc.status(runId).state());
        svc.awaitIdle(2_000);   // 等待队列线程收尾并释放面板共享租约
        assertTrue(svc.valuesOf(runId, D1).isEmpty(), "取消的 run 不得写 values");
        assertTrue(svc.values(REF, D1).isEmpty(), "取消的 run 不得发布 latest");
    }

    @Test
    void persistenceFailureMarksFailedAndDoesNotPublishMemory() throws Exception {
        var blocked = dir.resolve("blocked-root");
        Files.writeString(blocked, "not-a-dir", StandardCharsets.UTF_8);
        var svc = new DefaultFactorRunService(registry(), new Fake(false), blocked);
        assertThrows(IllegalStateException.class, () -> svc.submit(request()),
            "QUEUED 状态写失败必须 submit 失败");
        assertTrue(svc.valuesOf("fr-not-created", D1).isEmpty());
        assertTrue(svc.values(REF, D1).isEmpty(), "持久化失败不得发布内存");
    }

    @Test
    void cancelStatusWriteFailureReturnsFalseAndKeepsRun() throws Exception {
        var provider = new Fake(true);
        var svc = service(registry(), provider);
        String runId = svc.submit(request());
        assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
        assertEquals(FactorRunState.RUNNING, svc.status(runId).state());

        Path runDir = dir.resolve("values").resolve(runId);
        Files.createDirectories(runDir);
        Path sentinel = runDir.resolve("sentinel.txt");
        Files.writeString(sentinel, "keep", StandardCharsets.UTF_8);

        Path statusDir = dir.resolve("values").resolve("status");
        deleteRecursively(statusDir);
        Files.writeString(statusDir, "blocked", StandardCharsets.UTF_8);

        assertFalse(svc.cancel(runId), "状态写失败时 cancel 必须返回 false");
        assertEquals(FactorRunState.RUNNING, svc.status(runId).state(),
            "cancel 失败不得把 run 改成 CANCELLED");
        assertTrue(Files.isRegularFile(sentinel), "cancel 失败不得删除 run 目录");

        // 恢复状态路径后清理，避免后台队列阻塞。
        Files.deleteIfExists(statusDir);
        Files.createDirectories(statusDir);
        assertTrue(svc.cancel(runId));
        provider.gate.countDown();
        assertEquals(FactorRunState.CANCELLED, awaitTerminal(svc, runId).state());
        svc.awaitIdle(2_000);
    }

    private static void deleteRecursively(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    @Test
    void cancelAfterValuesWrittenCleansRunDirectory() throws Exception {
        var provider = new Fake(false, 250);   // 大量截面写文件，留出取消窗口
        var svc = service(registry(), provider);
        String runId = svc.submit(new FactorRunRequest(REF, D1, D2, "CN", Map.of(),
            provider.codes));
        Path runDir = dir.resolve("values").resolve(runId);

        long end = System.currentTimeMillis() + 5_000;
        boolean sawFile = false;
        while (System.currentTimeMillis() < end) {
            if (Files.isDirectory(runDir)) {
                try (var files = Files.list(runDir)) {
                    if (files.findAny().isPresent()) { sawFile = true; break; }
                }
            }
            Thread.sleep(1);
        }
        assertTrue(sawFile, "应先有 values 文件落盘");
        assertTrue(svc.cancel(runId), "此时应仍可取消");
        assertEquals(FactorRunState.CANCELLED, awaitTerminal(svc, runId).state());

        assertTrue(svc.valuesOf(runId, D1).isEmpty(), "取消后不得读到 values");
        // cancel 返回后后台写线程可能仍在收尾删除，等待目录清理完成（最多 2s）。
        long cleanupDeadline = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < cleanupDeadline
            && (Files.exists(runDir.resolve(".completed")) || Files.exists(runDir))) {
            Thread.sleep(10);
        }
        assertFalse(Files.exists(runDir.resolve(".completed")), "不得留下 COMPLETED marker");
        assertFalse(Files.exists(runDir), "取消后应删除 run 目录");
    }

    @Test
    void restartServiceReadsLatestPointerAndMarker() {
        var registry = registry();
        var svc = service(registry, new Fake(false));
        String runId = svc.submit(request());
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, runId).state());
        var original = svc.valuesOf(runId, D1);
        assertFalse(original.isEmpty());

        // 同一 valuesRoot 新建 service = 模拟重启；无 runId，只用 values(ref,date)
        var restarted = new DefaultFactorRunService(registry, new Fake(false),
            dir.resolve("values"));
        assertEquals(original, restarted.values(REF, D1),
            "重启后应通过 latest 指针读回最近完成 run");
        assertEquals(original, restarted.valuesOf(runId, D1),
            "重启后 valuesOf 应通过 .completed marker 读文件");
    }

    @Test
    void runningAndQueuedValuesOfAreEmpty() throws Exception {
        var provider = new Fake(true);
        var svc = service(registry(), provider);
        String running = svc.submit(request());
        String queued = svc.submit(request());
        assertTrue(provider.entered.await(2, TimeUnit.SECONDS));
        assertEquals(FactorRunState.RUNNING, svc.status(running).state());
        assertEquals(FactorRunState.QUEUED, svc.status(queued).state());

        assertTrue(svc.valuesOf(running, D1).isEmpty(), "RUNNING 不可读 values");
        assertTrue(svc.valuesOf(queued, D1).isEmpty(), "QUEUED 不可读 values");
        provider.gate.countDown();
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, running).state());
        assertEquals(FactorRunState.COMPLETED, awaitTerminal(svc, queued).state());
        svc.awaitIdle(2_000);
    }

    @Test
    void unconfiguredServiceFailsLoudly() {
        var svc = new DefaultFactorRunService();
        assertThrows(IllegalStateException.class, () -> svc.submit(request()));
    }
}
