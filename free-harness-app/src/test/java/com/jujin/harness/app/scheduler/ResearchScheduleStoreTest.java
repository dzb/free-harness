package com.jujin.harness.app.scheduler;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 自定义研究任务：只读白名单、参数归一化、持久化、CRUD 校验。 */
class ResearchScheduleStoreTest {

    private static ResearchScheduleStore store(Path dir) {
        return new ResearchScheduleStore(dir.resolve("schedules/research-tasks.json"));
    }

    @Test
    void createNormalizesAndPersists(@TempDir Path dir) {
        var store = store(dir);
        var task = store.create(JsonUtils.parseObject(
            "{\"name\":\"盘前简报\",\"kind\":\"brief\",\"time\":\"08:30\","
                + "\"weekdays\":[5,1,3],\"params\":{\"codes\":\"600519,000858\",\"days\":10}}"));

        assertEquals("brief", task.get("kind"));
        assertEquals("08:30", task.get("time"));
        assertEquals(List.of(1, 3, 5), task.get("weekdays"), "weekdays 排序去重");
        assertEquals(true, task.get("enabled"));
        assertTrue(String.valueOf(task.get("id")).startsWith("rt_"));
        @SuppressWarnings("unchecked")
        var params = (Map<String, Object>) task.get("params");
        assertEquals(List.of("600519", "000858"), params.get("codes"));
        assertEquals(10, params.get("days"));
        assertEquals(5, params.get("noteLimit"), "缺省值补齐");

        // 重新加载（新实例读同一文件）
        var reloaded = store(dir).list();
        assertEquals(1, reloaded.size());
        assertEquals("盘前简报", reloaded.get(0).get("name"));
    }

    @Test
    void updateIsPartialAndValidated(@TempDir Path dir) {
        var store = store(dir);
        var task = store.create(JsonUtils.parseObject(
            "{\"name\":\"周一复盘\",\"kind\":\"brief\",\"time\":\"20:00\"}"));
        String id = String.valueOf(task.get("id"));

        var paused = store.update(id, JsonUtils.parseObject("{\"enabled\":false}"));
        assertEquals(false, paused.get("enabled"));
        assertEquals("周一复盘", paused.get("name"));
        assertEquals("20:00", paused.get("time"), "未给字段沿用旧值");
        assertEquals(List.of(1, 2, 3, 4, 5), paused.get("weekdays"));

        var renamed = store.update(id, JsonUtils.parseObject("{\"name\":\"周一晚间复盘\"}"));
        assertEquals("周一晚间复盘", renamed.get("name"));
        assertTrue(store.delete(id));
        assertTrue(store.list().isEmpty());
    }

    @Test
    void rejectsInvalidInputs(@TempDir Path dir) {
        var store = store(dir);
        assertThrows(IllegalArgumentException.class, () -> store.create(JsonUtils.parseObject(
            "{\"name\":\"x\",\"kind\":\"trade\",\"time\":\"08:00\"}")), "非白名单 kind");
        assertThrows(IllegalArgumentException.class, () -> store.create(JsonUtils.parseObject(
            "{\"name\":\"x\",\"kind\":\"brief\",\"time\":\"8:00\"}")), "time 必须 HH:mm");
        assertThrows(IllegalArgumentException.class, () -> store.create(JsonUtils.parseObject(
            "{\"name\":\"x\",\"kind\":\"brief\",\"time\":\"08:00\",\"weekdays\":[0]}")));
        assertThrows(IllegalArgumentException.class, () -> store.create(JsonUtils.parseObject(
            "{\"name\":\"x\",\"kind\":\"brief\",\"time\":\"08:00\",\"params\":{\"codes\":[\"abc\"]}}")),
            "代码必须 6 位");
        assertThrows(IllegalArgumentException.class, () -> store.create(JsonUtils.parseObject(
            "{\"name\":\"x\",\"kind\":\"brief\",\"time\":\"08:00\",\"params\":{\"days\":99}}")),
            "days 越界");
        assertThrows(IllegalArgumentException.class, () -> store.update("nope",
            JsonUtils.parseObject("{\"enabled\":true}")));
    }

    @Test
    void duplicateNamesRejected(@TempDir Path dir) {
        var store = store(dir);
        store.create(JsonUtils.parseObject(
            "{\"name\":\"同名\",\"kind\":\"brief\",\"time\":\"08:00\"}"));
        assertThrows(IllegalArgumentException.class, () -> store.create(JsonUtils.parseObject(
            "{\"name\":\"同名\",\"kind\":\"brief\",\"time\":\"09:00\"}")));
    }

    @Test
    void taskLimitEnforced(@TempDir Path dir) {
        var store = store(dir);
        for (int i = 0; i < ResearchScheduleStore.MAX_TASKS; i++) {
            store.create(JsonUtils.parseObject("{\"name\":\"t" + i
                + "\",\"kind\":\"brief\",\"time\":\"08:00\"}"));
        }
        assertThrows(IllegalArgumentException.class, () -> store.create(JsonUtils.parseObject(
            "{\"name\":\"overflow\",\"kind\":\"brief\",\"time\":\"08:00\"}")));
    }

    @Test
    void runStatusIsPersistedAndSurvivesPatch(@TempDir Path dir) {
        var store = store(dir);
        var task = store.create(JsonUtils.parseObject(
            "{\"name\":\"状态\",\"kind\":\"brief\",\"time\":\"08:00\"}"));
        String id = String.valueOf(task.get("id"));

        store.markRunning(id);
        var running = store.list().get(0);
        assertEquals("running", running.get("lastStatus"));
        assertNotNull(running.get("lastRunAt"));

        store.markFinished(id, "ok", null, "20261130-080000-000", "/api/reports/x", 1234);
        var done = store.list().get(0);
        assertEquals("ok", done.get("lastStatus"));
        assertEquals("20261130-080000-000", done.get("lastReportId"));
        assertEquals("/api/reports/x", done.get("lastReportUrl"));
        assertEquals(1234, ((Number) done.get("lastDurationMs")).intValue());

        // PATCH 只改配置，不得抹掉运行记录
        store.update(id, JsonUtils.parseObject("{\"time\":\"09:00\"}"));
        var patched = store.list().get(0);
        assertEquals("ok", patched.get("lastStatus"));
        assertEquals("/api/reports/x", patched.get("lastReportUrl"));

        store.markRunning(id);
        store.resetStaleRunning();
        assertEquals("interrupted", store.list().get(0).get("lastStatus"));
    }

    @Test
    void kindsExposeOnlyReadOnlyWhitelist() {
        var kinds = ResearchScheduleStore.kinds();
        assertEquals(1, kinds.size());
        assertEquals("brief", kinds.get(0).get("id"));
        assertEquals(true, kinds.get(0).get("readOnly"));
    }
}
