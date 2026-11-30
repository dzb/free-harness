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
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 自定义研究任务执行器：到点判定、固定工具面、成功产物、失败可见。 */
class ResearchScheduleRunnerTest {

    private static ResearchScheduleRunner runner(Path dir, ToolDef briefTool) {
        var store = new ResearchScheduleStore(dir.resolve("schedules/tasks.json"));
        var abilities = new AbilityRegistry(List.of(new Ability() {
            @Override public String id() { return "brief"; }
            @Override public String title() { return "简报"; }
            @Override public String whenToUse() { return "日报"; }
            @Override public List<ToolDef> tools(Bindings run) { return List.of(briefTool); }
        }));
        var runtime = new ToolRuntime(
            new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        return new ResearchScheduleRunner(store, abilities, runtime,
            new ReportStore(dir.resolve("outputs/reports")),
            new WebhookClient(null, null, null));
    }

    private static ToolDef brief(String text) {
        return ToolDef.builder(ResearchScheduleRunner.BRIEF_TOOL)
            .description("d").readOnly().executor(args -> text).build();
    }

    private static Map<String, Object> task(String kind, Map<String, Object> params) {
        var t = new LinkedHashMap<String, Object>();
        t.put("id", "rt_test");
        t.put("name", "盘前简报");
        t.put("kind", kind);
        t.put("params", params);
        return t;
    }

    @Test
    void runsBriefAndWritesReport(@TempDir Path dir) {
        var r = runner(dir, brief("# 简报\n\n- 自选平稳"));
        var outcome = r.run(task("brief", Map.of("codes", List.of("600519"))));
        assertEquals("ok", outcome.get("status"), String.valueOf(outcome));
        assertNotNull(outcome.get("reportId"));
        assertTrue(String.valueOf(outcome.get("reportUrl")).startsWith("/api/reports/"));
        var reports = new ReportStore(dir.resolve("outputs/reports"));
        assertTrue(reports.resolve(String.valueOf(outcome.get("reportId"))).isPresent());
    }

    @Test
    void failuresAreReturnedNotThrown(@TempDir Path dir) {
        var boom = ToolDef.builder(ResearchScheduleRunner.BRIEF_TOOL)
            .description("d").readOnly()
            .executor(args -> { throw new IllegalStateException("行情源不可用"); })
            .build();
        var outcome = runner(dir, boom).run(task("brief", Map.of()));
        assertEquals("failed", outcome.get("status"));
        assertTrue(String.valueOf(outcome.get("error")).contains("不可用"),
            String.valueOf(outcome));
    }

    @Test
    void unknownKindRejected(@TempDir Path dir) {
        var outcome = runner(dir, brief("x")).run(task("trade", Map.of()));
        assertEquals("failed", outcome.get("status"));
        assertTrue(String.valueOf(outcome.get("error")).contains("不支持的任务类型"));
    }

    @Test
    void dueOnlyOnMatchingWeekdayAfterTimeAndOncePerDay() {
        var now = LocalDateTime.of(2026, 11, 30, 9, 0);
        int weekday = now.getDayOfWeek().getValue();
        var t = new LinkedHashMap<String, Object>();
        t.put("enabled", true);
        t.put("weekdays", List.of(weekday));
        t.put("time", "08:30");
        assertTrue(ResearchScheduleRunner.isDue(t, now));

        // 未到点
        assertFalse(ResearchScheduleRunner.isDue(t, now.withHour(7).withMinute(0)));
        // 星期不匹配
        t.put("weekdays", List.of(weekday == 1 ? 2 : 1));
        assertFalse(ResearchScheduleRunner.isDue(t, now));
        t.put("weekdays", List.of(weekday));
        // 今天已跑
        var last = LocalDateTime.of(now.toLocalDate(), java.time.LocalTime.NOON)
            .atZone(ZoneId.of("Asia/Shanghai")).toInstant().toString();
        t.put("lastRunAt", last);
        assertFalse(ResearchScheduleRunner.isDue(t, now));
        // 昨天跑过 → 今天仍可跑
        var yesterday = LocalDateTime.of(now.toLocalDate().minusDays(1), java.time.LocalTime.NOON)
            .atZone(ZoneId.of("Asia/Shanghai")).toInstant().toString();
        t.put("lastRunAt", yesterday);
        assertTrue(ResearchScheduleRunner.isDue(t, now));
        // 停用
        t.put("enabled", false);
        assertFalse(ResearchScheduleRunner.isDue(t, now));
    }
}
