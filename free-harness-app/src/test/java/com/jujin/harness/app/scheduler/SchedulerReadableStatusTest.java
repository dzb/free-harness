package com.jujin.harness.app.scheduler;

import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/** /api/scheduler/status 可读视图：现场用墙钟算 next，不再回放启动时的 "scheduled in N min"。 */
class SchedulerReadableStatusTest {

    private static long epochOf(LocalDateTime cn) {
        return cn.atZone(TimeUtils.CN_ZONE).toInstant().toEpochMilli();
    }

    @Test
    void snapshotShowsLiveNextAndNoStaleScheduledInText() {
        var state = new SchedulerState();
        state.putStatus("_status", "running");
        state.putStatus("_since", "2026-11-23T10:00:00Z");
        state.putStatus("data_collect", "ok @15:31");
        state.markRun("data_collect", epochOf(LocalDateTime.of(2026, 11, 23, 15, 31)));

        var view = state.readableSnapshot(LocalDateTime.of(2026, 11, 23, 18, 0));

        assertEquals("running", view.get("_status"));
        assertEquals("2026-11-23T10:00:00Z", view.get("_since"));
        assertEquals("ok @15:31 · next 15:30 (明天 · 今天已跑)", view.get("data_collect"));
        assertEquals("未运行 · next 17:00 (今天待补跑)", view.get("auto_diag"));
        assertEquals("未运行 · next 20:30 (今天)", view.get("batch_score"));
        assertEquals("未运行", view.get("agent_heartbeat"));
        assertTrue(view.containsKey("cleanup"), "七个每日任务都要出现");
        assertFalse(view.values().stream().anyMatch(v -> v.startsWith("scheduled in")),
            "旧文案不得再出现: " + view);
    }

    @Test
    void inFlightTaskIsShownAsQueued() {
        var state = new SchedulerState();
        state.putStatus("auto_diag", "queued @17:00");
        state.beginTask("auto_diag");

        var view = state.readableSnapshot(LocalDateTime.of(2026, 11, 23, 17, 0));

        assertEquals("排队中 · next 17:00 (今天待补跑)", view.get("auto_diag"));
        state.endTask("auto_diag");
    }

    @Test
    void manualOnlyTaskAppearsOnlyWhenItHasRun() {
        var state = new SchedulerState();
        state.putStatus("run_backtest", "ok @12:00");

        var view = state.readableSnapshot(LocalDateTime.of(2026, 11, 23, 18, 0));

        assertEquals("ok @12:00", view.get("run_backtest"));
        assertFalse(view.containsKey("nonexistent"));
    }
}
