package com.jujin.harness.market.collector;

import com.jujin.harness.kernel.BackgroundTaskMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 补数配额：已有任务返回 progress 并计 rejected；终态 metrics。 */
class BackfillQuotaTest {

    @TempDir
    Path dir;

    @AfterEach
    void cleanup() { BackgroundTaskMetrics.reset(); }

    private static DataBackfillService bare(Path dir) {
        return new DataBackfillService(dir, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> counters() {
        return (Map<String, Object>) BackgroundTaskMetrics.snapshot().get("backfill");
    }

    @Test
    void rejectedSubmitReturnsProgressAndCountsRejected() {
        BackgroundTaskMetrics.reset();
        var svc = bare(dir);
        var held = svc.backgroundQuota().tryAcquire();
        assertTrue(held.acquired());

        var progress = svc.backfill(Set.of(), List.of());

        assertNotNull(progress, "拒绝时必须返回现有进度（不破坏既有语义）");
        assertEquals(1L, counters().get("rejected"));
        held.close();
    }

    @Test
    void terminalOutcomeMapsToCompletedOrFailed() {
        BackgroundTaskMetrics.reset();
        var svc = bare(dir);

        var completed = new DataBackfillService.BackfillProgress();
        completed.status = "completed";
        svc.recordBackfillOutcome(completed);
        assertEquals(1L, counters().get("completed"));

        var cancelled = new DataBackfillService.BackfillProgress();
        cancelled.status = "cancelled";
        svc.recordBackfillOutcome(cancelled);
        assertEquals(1L, counters().get("failed"));
    }
}
