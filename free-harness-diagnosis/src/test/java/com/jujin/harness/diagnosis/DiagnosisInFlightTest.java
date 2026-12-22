package com.jujin.harness.diagnosis;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 诊断在途去重 — 同 key 并发只放行一个（防双击双份 LLM 计费）。 */
class DiagnosisInFlightTest {

    @Test
    void beginEndLifecycle() {
        var k = DiagnosisInFlight.key("CN", "600519", "value", "full");
        assertTrue(DiagnosisInFlight.begin(k));
        assertFalse(DiagnosisInFlight.begin(k), "在途期间重复触发必须被拒");
        DiagnosisInFlight.end(k);
        assertTrue(DiagnosisInFlight.begin(k), "释放后可再次领取");
        DiagnosisInFlight.end(k);
        assertEquals(0, DiagnosisInFlight.inFlight());
    }

    @Test
    void differentKeysIndependent() {
        var k1 = DiagnosisInFlight.key("CN", "600519", "value", "full");
        var k2 = DiagnosisInFlight.key("CN", "600519", "value", "light");
        var k3 = DiagnosisInFlight.key("CN", "600519", "momentum", "full");
        assertTrue(DiagnosisInFlight.begin(k1));
        assertTrue(DiagnosisInFlight.begin(k2), "mode 不同可并行");
        assertTrue(DiagnosisInFlight.begin(k3), "style 不同可并行");
        DiagnosisInFlight.end(k1); DiagnosisInFlight.end(k2); DiagnosisInFlight.end(k3);
    }

    @Test
    void concurrentBegin_exactlyOneWins() throws Exception {
        String key = DiagnosisInFlight.key("CN", "300750", "value", "full");
        int n = 8;
        var start = new CountDownLatch(1);
        var winners = new AtomicInteger();
        var threads = new Thread[n];
        for (int i = 0; i < n; i++) {
            threads[i] = Thread.ofVirtual().start(() -> {
                try { start.await(); } catch (InterruptedException ignored) { }
                if (DiagnosisInFlight.begin(key)) winners.incrementAndGet();
            });
        }
        start.countDown();
        for (var t : threads) t.join(10_000);
        assertEquals(1, winners.get(), "同 key 并发 begin 只能有一个成功");
        DiagnosisInFlight.end(key);
    }

    @Test
    void activeForShowsEachModeAndItsOwnStartTime() {
        assertTrue(DiagnosisInFlight.begin("CN", "300750", "momentum", "full"));
        assertTrue(DiagnosisInFlight.begin("CN", "300750", "momentum", "light"));
        try {
            var active = DiagnosisInFlight.activeFor("CN", "300750");
            assertEquals(2, active.size(), "同码不同 mode 应各自在途");
            assertEquals(java.util.Set.of("full", "light"),
                active.stream().map(DiagnosisInFlight.Active::mode)
                    .collect(java.util.stream.Collectors.toSet()));
            assertTrue(active.stream().allMatch(a -> a.startedAtMs() > 0));
        } finally {
            DiagnosisInFlight.end("CN", "300750", "momentum", "full");
            DiagnosisInFlight.end("CN", "300750", "momentum", "light");
        }
    }
}
