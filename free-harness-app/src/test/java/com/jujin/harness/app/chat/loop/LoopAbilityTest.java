package com.jujin.harness.app.chat.loop;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.SessionProgramScheduler;
import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Loop 工具面：参数解析、错误、会话隔离、更新/删除。 */
class LoopAbilityTest {

    private static final long NOW = 1_794_000_000_000L;
    private static final DateTimeFormatter CN_FORMAT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private LoopTaskStore store;
    private SessionProgramScheduler scheduler;
    private LoopAbility ability;

    @BeforeEach
    void setUp() {
        store = new LoopTaskStore();
        scheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        var service = new LoopService(store, scheduler, task -> ProgramResult.success("ok"),
            sid -> true, true, () -> NOW, TestExecutors.direct());
        ability = new LoopAbility(service);
    }

    private ToolDef tool(String name, String sessionId) {
        return ability.tools(Ability.Bindings.of("sessionId", sessionId)).stream()
            .filter(t -> t.name().equals(name))
            .findFirst()
            .orElseThrow(() -> new AssertionError("缺少工具: " + name));
    }

    private String call(String name, String sessionId, String json) throws Exception {
        return tool(name, sessionId).execute(JsonUtils.parseObject(json));
    }

    @Test
    void createIntervalSchedulesFromNowPlusInterval() throws Exception {
        String out = call("loop_create", "s1",
            "{\"prompt\":\"看自选股\",\"interval_minutes\":5}");
        var task = JsonUtils.parseObject(out).getObject("task");
        assertNotNull(task, out);
        String id = task.getString("id");

        var saved = store.get("s1", id);
        assertNotNull(saved);
        assertEquals("看自选股", saved.prompt());
        assertEquals(300_000, saved.intervalMs());
        assertEquals(NOW + 300_000, saved.nextRunAt());
        assertTrue(saved.enabled());
        assertEquals(id, scheduler.pending("s1").get(0).taskId());
    }

    @Test
    void createRunAtOnlyIsOneShot() throws Exception {
        String runAt = "2026-12-12 09:30";
        String out = call("loop_create", "s1",
            "{\"prompt\":\"开盘提醒\",\"run_at\":\"" + runAt + "\"}");
        var task = JsonUtils.parseObject(out).getObject("task");
        var saved = store.get("s1", task.getString("id"));

        assertEquals(0, saved.intervalMs(), "只给 run_at = 一次性");
        assertTrue(saved.oneShot());
        assertEquals(expectedEpoch(runAt), saved.nextRunAt());
    }

    @Test
    void createRunNowIsDueImmediately() throws Exception {
        String out = call("loop_create", "s1",
            "{\"prompt\":\"现在跑\",\"interval_minutes\":10,\"run_now\":true}");
        var saved = store.get("s1", JsonUtils.parseObject(out).getObject("task").getString("id"));
        assertEquals(NOW, saved.nextRunAt());
        assertEquals(600_000, saved.intervalMs());
    }

    @Test
    void createValidatesArguments() throws Exception {
        assertTrue(call("loop_create", "s1", "{\"interval_minutes\":5}")
            .contains("prompt 不能为空"));
        assertTrue(call("loop_create", "s1", "{\"prompt\":\"x\"}")
            .contains("interval_minutes 或 run_at"));
        assertTrue(call("loop_create", "s1",
            "{\"prompt\":\"x\",\"interval_minutes\":0}").contains("1-10080"));
        assertTrue(call("loop_create", "s1",
            "{\"prompt\":\"x\",\"interval_minutes\":10081}").contains("1-10080"));
        assertTrue(call("loop_create", "s1",
            "{\"prompt\":\"x\",\"run_at\":\"2026/12/12 9:30\"}").contains("yyyy-MM-dd HH:mm"));
        assertTrue(call("loop_create", "s1",
            "{\"prompt\":\"" + "x".repeat(LoopTask.MAX_PROMPT_CHARS + 1)
                + "\",\"interval_minutes\":5}").contains("4000"));
        assertTrue(store.list("s1").isEmpty(), "失败不落任务");
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void createRequiresSessionBinding() throws Exception {
        var tool = ability.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("loop_create")).findFirst().orElseThrow();
        assertTrue(tool.execute(JsonUtils.parseObject("{\"prompt\":\"x\",\"interval_minutes\":5}"))
            .contains("缺少会话上下文"));
    }

    @Test
    void listOnlyReturnsCurrentSession() throws Exception {
        call("loop_create", "s1", "{\"prompt\":\"A\",\"interval_minutes\":5}");
        call("loop_create", "s2", "{\"prompt\":\"B\",\"interval_minutes\":5}");

        var body = JsonUtils.parseObject(call("loop_list", "s1", "{}"));
        assertEquals(1, body.getInt("count"));
        assertEquals("A", body.getArray("tasks").getObject(0).getString("prompt"));
        assertNotNull(body.getArray("tasks").getObject(0).getString("next_run"));
    }

    @Test
    void updateChangesPromptIntervalAndEnabled() throws Exception {
        String id = JsonUtils.parseObject(call("loop_create", "s1",
            "{\"prompt\":\"旧提示\",\"interval_minutes\":5}")).getObject("task").getString("id");
        long firstNext = store.get("s1", id).nextRunAt();

        // 只改 prompt：下次执行时间不变
        call("loop_update", "s1",
            "{\"task_id\":\"" + id + "\",\"prompt\":\"新提示\"}");
        var prompted = store.get("s1", id);
        assertEquals("新提示", prompted.prompt());
        assertEquals(firstNext, prompted.nextRunAt());

        // 改 interval：从 now 重算
        call("loop_update", "s1",
            "{\"task_id\":\"" + id + "\",\"interval_minutes\":30}");
        var rescheduled = store.get("s1", id);
        assertEquals(1_800_000, rescheduled.intervalMs());
        assertEquals(NOW + 1_800_000, rescheduled.nextRunAt());

        // 停用：撤销调度
        call("loop_update", "s1",
            "{\"task_id\":\"" + id + "\",\"enabled\":false}");
        assertFalse(store.get("s1", id).enabled());
        assertTrue(scheduler.pending("s1").isEmpty());

        // 重新启用并立即到期
        call("loop_update", "s1",
            "{\"task_id\":\"" + id + "\",\"enabled\":true,\"run_now\":true}");
        var rerun = store.get("s1", id);
        assertTrue(rerun.enabled());
        assertEquals(NOW, rerun.nextRunAt());
        assertEquals(1, scheduler.pending("s1").size());
    }

    @Test
    void updateValidatesArguments() throws Exception {
        String id = JsonUtils.parseObject(call("loop_create", "s1",
            "{\"prompt\":\"x\",\"interval_minutes\":5}")).getObject("task").getString("id");

        assertTrue(call("loop_update", "s1", "{\"task_id\":\"" + id + "\"}")
            .contains("至少提供"));
        assertTrue(call("loop_update", "s1",
            "{\"task_id\":\"" + id + "\",\"interval_minutes\":0}").contains("1-10080"));
        assertTrue(call("loop_update", "s1",
            "{\"task_id\":\"missing\",\"prompt\":\"y\"}").contains("任务不存在"));
    }

    @Test
    void deleteRemovesTaskAndCancelsSchedule() throws Exception {
        String id = JsonUtils.parseObject(call("loop_create", "s1",
            "{\"prompt\":\"x\",\"interval_minutes\":5}")).getObject("task").getString("id");
        assertEquals(1, scheduler.pending("s1").size());

        assertTrue(call("loop_delete", "s1", "{\"task_id\":\"" + id + "\"}").contains("已删除"));
        assertNull(store.get("s1", id));
        assertTrue(scheduler.pending("s1").isEmpty());
        assertTrue(call("loop_delete", "s1", "{\"task_id\":\"" + id + "\"}")
            .contains("任务不存在"));
    }

    @Test
    void writeToolsStayUnderApprovalAndListIsReadOnly() {
        assertFalse(ability.autoAllow("loop_create", false), "写工具默认审批");
        assertFalse(ability.autoAllow("loop_update", false));
        assertFalse(ability.autoAllow("loop_delete", false));
        assertTrue(ability.autoAllow("loop_list", true));
        assertTrue(tool("loop_list", "s1").readOnly());
        assertFalse(tool("loop_create", "s1").readOnly());
        // 硬审批闸：AUTO 模式与「总是允许」记忆都不能自动建/改/删
        assertTrue(tool("loop_create", "s1").alwaysAsk());
        assertTrue(tool("loop_update", "s1").alwaysAsk());
        assertTrue(tool("loop_delete", "s1").alwaysAsk());
        assertFalse(tool("loop_list", "s1").alwaysAsk());
    }

    private static long expectedEpoch(String cn) {
        return LocalDateTime.parse(cn, CN_FORMAT)
            .atZone(TimeUtils.CN_ZONE).toInstant().toEpochMilli();
    }
}
