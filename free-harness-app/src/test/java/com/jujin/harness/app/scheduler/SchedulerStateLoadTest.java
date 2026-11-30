package com.jujin.harness.app.scheduler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 状态文件载入：结构键不得被当成任务（实测 2026-11-20 回归）。
 *
 * <p>真实用户的 {@code runtime/scheduler.json} 里 {@code status} 段混进了
 * {@code "lastRunAt":"{\"data_collect\":1794456636230}"} —— 旧版本把根上的
 * {@code lastRunAt} 整段当任务名塞进了 taskStatus。载入时必须自愈，否则
 * /api/scheduler/status 与 get_system_status 的 scheduler 快照会多出一个假任务。
 */
class SchedulerStateLoadTest {

    private static SchedulerState load(Path file) {
        var state = new SchedulerState();
        state.attach(file);
        return state;
    }

    @Test
    void pollutedStructuralKeyIsDroppedOnLoad(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("scheduler.json");
        // 复刻实测污染形态：status 里带 lastRunAt（值是一整段 JSON）
        Files.writeString(file, "{\"status\":{"
            + "\"lastRunAt\":\"{\\\"data_collect\\\":1794456636230}\","
            + "\"data_collect\":\"ok @15:30\","
            + "\"nonexistent\":\"manual-error: Unknown task: nonexistent\","
            + "\"_status\":\"running\"},"
            + "\"lastRunAt\":{\"data_collect\":1794456636230}}");

        var snap = load(file).statusSnapshot();

        assertFalse(snap.containsKey("lastRunAt"), "结构键不是任务: " + snap);
        assertFalse(snap.containsKey("nonexistent"), "未知任务名必须丢弃: " + snap);
        assertEquals("ok @15:30", snap.get("data_collect"));
        assertEquals("running", snap.get("_status"));
        assertEquals(1794456636230L, load(file).lastRunAt("data_collect"),
            "lastRunAt 仍按结构段恢复");
    }

    @Test
    void legacyFlatFormatStillLoadsButSkipsLastRunAt(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("scheduler.json");
        // 更旧的平铺格式：根上直接是任务名 + lastRunAt
        Files.writeString(file, "{\"data_collect\":\"ok @15:30\","
            + "\"typo_task\":\"manual-error: Unknown task: typo_task\","
            + "\"lastRunAt\":\"{\\\"data_collect\\\":1794456636230}\"}");

        var snap = load(file).statusSnapshot();

        assertEquals("ok @15:30", snap.get("data_collect"));
        assertFalse(snap.containsKey("lastRunAt"), "平铺格式也不得把 lastRunAt 当任务: " + snap);
        assertFalse(snap.containsKey("typo_task"), "未知任务名必须丢弃: " + snap);
    }

    @Test
    void cleanStateLoadsUnchanged(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("scheduler.json");
        Files.writeString(file, "{\"status\":{\"auto_diag\":\"scheduled in 432 min\","
            + "\"_status\":\"running\"},\"lastRunAt\":{\"auto_diag\":123}}");

        var state = load(file);
        assertEquals("scheduled in 432 min", state.statusSnapshot().get("auto_diag"));
        assertEquals(123L, state.lastRunAt("auto_diag"));
    }
}
