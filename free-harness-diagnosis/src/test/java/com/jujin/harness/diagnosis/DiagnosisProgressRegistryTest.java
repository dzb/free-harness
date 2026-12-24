package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 诊断进度台账：节点聚合、快照字段、预算/耗时、按 mode 取消选择。 */
class DiagnosisProgressRegistryTest {

    @BeforeEach
    @AfterEach
    void reset() { DiagnosisProgressRegistry.resetForTests(); }

    @Test
    @SuppressWarnings("unchecked")
    void recordsNodeLifecycleIntoSnapshot() {
        var run = DiagnosisProgressRegistry.begin("CN", "300750", "momentum", "full", 25 * 60_000L);
        DiagnosisProgressRegistry.record(run, DiagnosisEvent.start("collect", "数据采集", 10));
        DiagnosisProgressRegistry.record(run, DiagnosisEvent.done("collect", "数据采集", 10,
            "neutral", "ok"));
        DiagnosisProgressRegistry.record(run, DiagnosisEvent.start("analyst_technical", "技术面分析", 20));

        var snap = run.snapshot();
        assertEquals("running", snap.get("state"));
        assertEquals("full", snap.get("mode"));
        assertEquals("momentum", snap.get("style"));
        assertEquals("CN", snap.get("market"));
        assertEquals(25 * 60_000L, ((Number) snap.get("timeoutMs")).longValue());
        assertEquals(1, ((Number) snap.get("completedNodes")).intValue());
        assertEquals(2, ((Number) snap.get("nodeCount")).intValue());
        var current = (Map<String, Object>) snap.get("currentNode");
        assertNotNull(current, "应暴露当前 running 节点");
        assertEquals("analyst_technical", current.get("node"));
        var nodes = (java.util.List<Map<String, Object>>) snap.get("nodes");
        assertEquals(2, nodes.size());
        assertTrue(nodes.stream().anyMatch(n -> "collect".equals(n.get("node"))
            && "done".equals(n.get("status")) && n.get("elapsedMs") != null));

        DiagnosisProgressRegistry.finish(run, "succeeded", null);
        var done = run.snapshot();
        assertEquals("succeeded", done.get("state"));
        assertNull(done.get("currentNode"));
        assertNotNull(done.get("finishedAt"));
        assertTrue(((Number) done.get("remainingMs")).longValue() == 0L);
    }

    @Test
    void errorNodeCarriesMessageAndIsCountedCompleted() {
        var run = DiagnosisProgressRegistry.begin("CN", "300750", "momentum", "full", 60_000L);
        DiagnosisProgressRegistry.record(run, DiagnosisEvent.start("pm", "最终决策", 90));
        DiagnosisProgressRegistry.record(run, DiagnosisEvent.error("pm", "最终决策", 90, "boom"));
        @SuppressWarnings("unchecked")
        var nodes = (java.util.List<Map<String, Object>>) run.snapshot().get("nodes");
        assertTrue(nodes.stream().anyMatch(n -> "error".equals(n.get("status"))
            && "boom".equals(n.get("message"))));
        assertEquals(1, ((Number) run.snapshot().get("completedNodes")).intValue());
    }

    @Test
    void cancelAndFinishRaceNeverLeavesActiveRunOrBlocksNextLease() throws Exception {
        for (int i = 0; i < 200; i++) {
            var run = DiagnosisProgressRegistry.begin("CN", "300750", "momentum", "race" + i,
                60_000L);
            var start = new java.util.concurrent.CountDownLatch(1);
            var canceller = Thread.ofVirtual().start(() -> {
                try { start.await(); } catch (InterruptedException ignored) { }
                run.requestCancel();
            });
            var finisher = Thread.ofVirtual().start(() -> {
                try { start.await(); } catch (InterruptedException ignored) { }
                DiagnosisProgressRegistry.finish(run, "succeeded", null);
            });
            start.countDown();
            canceller.join(10_000);
            finisher.join(10_000);
            assertFalse(run.active(), "terminal transition must win over requestCancel at i=" + i);
            var next = DiagnosisProgressRegistry.tryBegin("CN", "300750", "momentum",
                "race" + i, 60_000L);
            assertNotNull(next, "finished run must release single-flight key at i=" + i);
            DiagnosisProgressRegistry.finish(next, "succeeded", null);
        }
    }

    @Test
    void modeFilteredCancelOnlyTouchesRequestedMode() {
        var full = DiagnosisProgressRegistry.begin("CN", "300750", "momentum", "full", 60_000L);
        var light = DiagnosisProgressRegistry.begin("CN", "300750", "momentum", "light", 60_000L);

        var cancelled = DiagnosisProgressRegistry.cancelForCode("300750", "light");
        assertEquals(1, cancelled.size());
        assertEquals("cancelling", light.state());
        assertTrue(light.cancelRequested());
        assertEquals("running", full.state());
        assertFalse(full.cancelRequested());

        DiagnosisProgressRegistry.finish(light, "cancelled", "cancelled by user");
        assertEquals("cancelled", light.state());
        var all = DiagnosisProgressRegistry.runsForCode("300750");
        assertEquals(2, all.size());
    }
}
