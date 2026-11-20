package com.jujin.harness.app.scheduler;

import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** get_scheduler_status：精简形状（tasks + heartbeat）/ 错误提取 / 下次计划时间。 */
class SchedulerStatusAbilityTest {

    private static Map<String, String> status() {
        var m = new LinkedHashMap<String, String>();
        m.put("_status", "running");
        m.put("_since", "2026-11-20T08:00:00Z");
        m.put("data_collect", "ok @15:30");
        m.put("auto_diag", "error: 数据源限流");
        m.put("agent_heartbeat", "ok @09:05");
        return m;
    }

    private static SchedulerStatusAbility ability() {
        return SchedulerStatusAbility.withSources(
            () -> status(),
            name -> "data_collect".equals(name) ? 1_763_000_000_000L : 0L,
            name -> "data_collect".equals(name));
    }

    @Test
    void snapshotIsCompactAndSplitsHeartbeat() {
        var m = ability().snapshot();
        assertEquals(true, m.get("running"));
        assertEquals("2026-11-20T08:00:00Z", m.get("startedAt"));

        @SuppressWarnings("unchecked")
        var tasks = (List<Map<String, Object>>) m.get("tasks");
        assertEquals(2, tasks.size(), "心跳单列，不得混进任务清单");
        var names = tasks.stream().map(t -> String.valueOf(t.get("name"))).toList();
        assertFalse(names.contains("_status"), "内部字段不进任务清单");
        assertFalse(names.contains("agent_heartbeat"));

        var data = tasks.stream().filter(t -> "data_collect".equals(t.get("name")))
            .findFirst().orElseThrow();
        assertEquals("ok @15:30", data.get("lastStatus"));
        assertNotNull(data.get("lastRunAt"));
        assertNotNull(data.get("nextRunAt"));
        assertEquals(true, data.get("running"));
        assertFalse(data.containsKey("lastError"), "成功状态不得带 lastError");

        var diag = tasks.stream().filter(t -> "auto_diag".equals(t.get("name")))
            .findFirst().orElseThrow();
        assertEquals("数据源限流", diag.get("lastError"));
        assertNull(diag.get("lastRunAt"));
        assertEquals(false, diag.get("running"));

        @SuppressWarnings("unchecked")
        var hb = (Map<String, Object>) m.get("heartbeat");
        assertEquals("ok @09:05", hb.get("lastStatus"));
        assertEquals(5, hb.get("intervalMinutes"));
    }

    @Test
    void emptyStateStillReturnsShape() {
        var m = SchedulerStatusAbility.withSources(Map::of, n -> 0L, n -> false).snapshot();
        assertEquals(false, m.get("running"));
        assertTrue(((List<?>) m.get("tasks")).isEmpty());
        assertNotNull(m.get("heartbeat"));
    }

    @Test
    void nextRunUsesDailyScheduleAcrossMidnight() {
        // 10:00 → 今天 15:30
        assertTrue(SchedulerStatusAbility.nextRunAt("data_collect", LocalTime.of(10, 0))
            .endsWith("T15:30"));
        // 16:00 → 明天 15:30
        var at16 = SchedulerStatusAbility.nextRunAt("data_collect", LocalTime.of(16, 0));
        assertTrue(at16.endsWith("T15:30"), at16);
        var at10 = SchedulerStatusAbility.nextRunAt("data_collect", LocalTime.of(10, 0));
        assertTrue(at10.substring(0, 10).compareTo(at16.substring(0, 10)) < 0,
            "过了点必须推到次日: " + at10 + " vs " + at16);
        // 心跳按固定周期
        assertTrue(SchedulerStatusAbility.nextRunAt("agent_heartbeat", LocalTime.of(9, 5))
            .endsWith("T09:10"));
        // 盘前刷新 09:00 也要在表里（真实调度器的第七个任务）
        assertNotNull(SchedulerStatusAbility.nextRunAt("pre_market", LocalTime.of(9, 5)));
        // 未知任务不编造
        assertNull(SchedulerStatusAbility.nextRunAt("no_such_task", LocalTime.of(9, 5)));
    }

    @Test
    void errorExtractionCoversManualErrors() {
        assertEquals("源限流", SchedulerStatusAbility.errorOf("error: 源限流"));
        assertEquals("手动失败", SchedulerStatusAbility.errorOf("manual-error: 手动失败"));
        assertNull(SchedulerStatusAbility.errorOf("ok @15:30"));
        assertNull(SchedulerStatusAbility.errorOf("scheduled in 12 min"));
        assertNull(SchedulerStatusAbility.errorOf(null));
    }
}
