package com.jujin.harness.app.scheduler;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolRuntime;
import com.jujin.harness.app.research.ReportStore;
import com.jujin.harness.infra.notification.WebhookClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 定时研究任务的 agent 工具面：创建/查看/暂停/试跑与审批边界。 */
class ResearchScheduleAbilityTest {

    private static ResearchScheduleAbility ability(Path dir, ResearchScheduleRunner[] out) {
        var store = new ResearchScheduleStore(dir.resolve("schedules/tasks.json"));
        var brief = ToolDef.builder("get_research_brief").description("d").readOnly()
            .executor(args -> "# 简报\n\n- 自选平稳").build();
        var registry = new AbilityRegistry(List.of(new Ability() {
            @Override public String id() { return "brief"; }
            @Override public String title() { return "简报"; }
            @Override public String whenToUse() { return "日报"; }
            @Override public List<ToolDef> tools(Bindings run) { return List.of(brief); }
        }));
        var runner = new ResearchScheduleRunner(store, registry,
            new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW)),
            new ReportStore(dir.resolve("outputs/reports")),
            new WebhookClient(null, null, null));
        out[0] = runner;
        return new ResearchScheduleAbility(store, runner);
    }

    private static ToolDef tool(ResearchScheduleAbility a, String name) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void createListPauseAndRun(@TempDir Path dir) throws Exception {
        var runner = new ResearchScheduleRunner[1];
        var a = ability(dir, runner);

        String created = tool(a, "create_research_task").execute(JsonUtils.parseObject(
            "{\"name\":\"盘前简报\",\"time\":\"08:30\",\"weekdays\":[1,2,3,4,5],"
                + "\"codes\":\"600519\",\"days\":5}"));
        assertTrue(created.contains("\"kind\":\"brief\""), created);
        assertTrue(created.contains("\"codes\":[\"600519\"]"), created);
        assertTrue(created.contains("run_research_task"), created);

        String id = JsonUtils.parseObject(created.split("\n")[0]).getString("id");
        String listed = tool(a, "list_research_tasks").execute(JsonUtils.parseObject("{}"));
        assertTrue(listed.contains("盘前简报") && listed.contains(id), listed);

        String paused = tool(a, "set_research_task_enabled").execute(JsonUtils.parseObject(
            "{\"id\":\"" + id + "\",\"enabled\":false}"));
        assertTrue(paused.contains("\"enabled\":false"), paused);

        String run = tool(a, "run_research_task").execute(JsonUtils.parseObject(
            "{\"id\":\"" + id + "\"}"));
        assertTrue(run.contains("\"status\":\"ok\""), run);
        assertTrue(run.contains("/api/reports/"), run);
        assertTrue(run.contains("不占用当天定时执行"), run);

        String after = tool(a, "list_research_tasks").execute(JsonUtils.parseObject("{}"));
        assertTrue(after.contains("\"lastStatus\":\"ok\""), after);
        assertTrue(after.contains("lastManualRunAt"), after);
        assertFalse(after.contains("\"lastRunAt\""), "手动试跑不应写定时执行时间: " + after);
    }

    @Test
    void runIsRejectedWhileTaskActive(@TempDir Path dir) throws Exception {
        var runner = new ResearchScheduleRunner[1];
        var a = ability(dir, runner);
        var task = JsonUtils.parseObject(tool(a, "create_research_task").execute(
            JsonUtils.parseObject("{\"name\":\"x\",\"time\":\"08:00\"}")).split("\n")[0]);
        String id = task.getString("id");
        assertTrue(runner[0].begin(id));
        try {
            String out = tool(a, "run_research_task").execute(
                JsonUtils.parseObject("{\"id\":\"" + id + "\"}"));
            assertTrue(out.contains("正在执行中"), out);
        } finally {
            runner[0].end(id);
        }
    }

    @Test
    void approvalBoundaries(@TempDir Path dir) {
        var a = ability(dir, new ResearchScheduleRunner[1]);
        assertTrue(a.autoAllow("list_research_tasks", true));
        assertTrue(a.autoAllow("set_research_task_enabled", false), "暂停/恢复可逆，免二次确认");
        assertTrue(a.autoAllow("rename_research_task", false), "改名本地可逆，免二次确认");
        assertFalse(a.autoAllow("create_research_task", false), "创建改变未来行为，走审批");
        assertFalse(a.autoAllow("run_research_task", false), "试跑会产生报告/通知，走审批");
        assertFalse(a.autoAllow("delete_research_task", false), "删除不可恢复，走审批");
    }

    @Test
    void renameAndDelete(@TempDir Path dir) throws Exception {
        var runner = new ResearchScheduleRunner[1];
        var a = ability(dir, runner);
        var created = JsonUtils.parseObject(tool(a, "create_research_task").execute(
            JsonUtils.parseObject("{\"name\":\"旧名字\",\"time\":\"08:00\"}")).split("\n")[0]);
        String id = created.getString("id");

        String renamed = tool(a, "rename_research_task").execute(JsonUtils.parseObject(
            "{\"id\":\"" + id + "\",\"name\":\"新名字\"}"));
        assertTrue(renamed.contains("\"name\":\"新名字\""), renamed);
        String listed = tool(a, "list_research_tasks").execute(JsonUtils.parseObject("{}"));
        assertTrue(listed.contains("新名字"), listed);
        assertFalse(listed.contains("旧名字"), listed);

        // 重名拒绝
        var second = JsonUtils.parseObject(tool(a, "create_research_task").execute(
            JsonUtils.parseObject("{\"name\":\"另一个\",\"time\":\"09:00\"}")).split("\n")[0]);
        String secondId = second.getString("id");
        String dup = tool(a, "rename_research_task").execute(JsonUtils.parseObject(
            "{\"id\":\"" + secondId + "\",\"name\":\"新名字\"}"));
        assertTrue(dup.contains("改名失败") && dup.contains("已存在"), dup);

        // 执行中拒绝删除；结束后可删
        assertTrue(runner[0].begin(id));
        try {
            String blocked = tool(a, "delete_research_task").execute(
                JsonUtils.parseObject("{\"id\":\"" + id + "\"}"));
            assertTrue(blocked.contains("正在执行中"), blocked);
        } finally {
            runner[0].end(id);
        }
        String deleted = tool(a, "delete_research_task").execute(
            JsonUtils.parseObject("{\"id\":\"" + id + "\"}"));
        assertTrue(deleted.contains("\"deleted\":\"" + id + "\""), deleted);
        String again = tool(a, "delete_research_task").execute(
            JsonUtils.parseObject("{\"id\":\"" + id + "\"}"));
        assertTrue(again.contains("任务不存在"), again);
    }

    @Test
    void invalidCreateReturnsReason(@TempDir Path dir) throws Exception {
        var a = ability(dir, new ResearchScheduleRunner[1]);
        String out = tool(a, "create_research_task").execute(
            JsonUtils.parseObject("{\"name\":\"x\",\"time\":\"8:00\"}"));
        assertTrue(out.contains("创建失败"), out);
        assertTrue(out.contains("HH:mm"), out);
    }
}
