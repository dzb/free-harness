package com.jujin.harness.app.scheduler;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 定时研究任务的 agent 工具面 — 让模型在用户明确要求时创建/暂停/查看/试跑。
 *
 * <p>审批：查看只读自动放行；暂停/恢复是本地可逆状态，自动放行；创建与试跑会改变
 * 未来行为并产生通知/报告，走正常审批（HITL），不在这里静默放行。
 *
 * <p>边界：任务类型仍受 {@link ResearchScheduleStore#kinds()} 白名单约束；工具不暴露
 * 任意 prompt/工具名，只能填结构化参数。
 */
public final class ResearchScheduleAbility implements Ability {

    private final ResearchScheduleStore store;
    private final ResearchScheduleRunner runner;

    @com.jujin.freeway.ioc.annotation.Inject
    public ResearchScheduleAbility(ResearchScheduleStore store, ResearchScheduleRunner runner) {
        this.store = store;
        this.runner = runner;
    }

    @Override public String id() { return "research-schedule"; }

    @Override public String title() { return "定时研究任务"; }

    @Override public String whenToUse() {
        return "用户明确要求「以后每周/每天帮我生成研究简报」「暂停/恢复定时任务」"
            + "「看看我有哪些定时任务」「先试跑一下」时用；不要自行创建定时任务。";
    }

    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        // 暂停/改名是本地可逆状态；创建、试跑、删除会改变未来行为或销毁配置，走审批
        return readOnly || "set_research_task_enabled".equals(toolName)
            || "rename_research_task".equals(toolName);
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(listTool(), createTool(), renameTool(), setEnabledTool(),
            runTool(), deleteTool());
    }

    private ToolDef listTool() {
        return ToolDef.builder("list_research_tasks")
            .description("列出用户的定时研究任务（只读）：名称、时间、星期、启用状态、"
                + "最近一次定时/手动执行状态与报告地址。需要任务 id 时先调用它。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                var rows = new ArrayList<Map<String, Object>>();
                for (var t : store.list()) {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("id", t.get("id"));
                    m.put("name", t.get("name"));
                    m.put("kind", t.get("kind"));
                    m.put("time", t.get("time"));
                    m.put("weekdays", t.get("weekdays"));
                    m.put("enabled", t.get("enabled"));
                    m.put("params", t.get("params"));
                    copy(t, m, "lastStatus");
                    copy(t, m, "lastRunAt");
                    copy(t, m, "lastManualRunAt");
                    copy(t, m, "lastReportUrl");
                    copy(t, m, "lastError");
                    rows.add(m);
                }
                return JsonUtils.toJson(Map.of("count", rows.size(), "tasks", rows));
            })
            .build();
    }

    private ToolDef createTool() {
        return ToolDef.builder("create_research_task")
            .description("创建定时研究任务（写；需用户明确要求）。当前仅支持 kind=brief："
                + "按设定时间生成研究简报。time=HH:mm（北京时间），weekdays 1–7（默认工作日）。"
                + "创建后任务由调度器执行，结果写报告并推送通知。")
            .param("name", "任务名称（唯一，≤60 字）")
            .param("time", "执行时间 HH:mm（北京时间）")
            .param("kind", "string", false, "任务类型（默认 brief，当前唯一白名单）")
            .param("weekdays", "array", false, "星期几执行：1=周一…7=周日（默认 [1,2,3,4,5]）")
            .param("codes", "string", false, "限定股票代码，逗号分隔（省略=账户自选，最多 20 只）")
            .param("days", "integer", false, "简报诊断回看天数（默认 7，1–60）")
            .param("noteLimit", "integer", false, "简报附带笔记条数（默认 5，0–20）")
            .timeoutMs(10_000)
            .executor(args -> {
                String name = args != null ? args.getString("name") : null;
                String time = args != null ? args.getString("time") : null;
                if (name == null || name.isBlank()) return "name 参数缺失";
                if (time == null || time.isBlank()) return "time 参数缺失";
                String kind = args.getString("kind");
                if (kind == null || kind.isBlank()) kind = "brief";

                var body = new LinkedHashMap<String, Object>();
                body.put("name", name);
                body.put("kind", kind);
                body.put("time", time);
                var wd = args.getArray("weekdays");
                if (wd != null) {
                    var list = new ArrayList<Integer>();
                    for (int i = 0; i < wd.size(); i++) {
                        Integer v = wd.getInt(i);
                        if (v != null) list.add(v);
                    }
                    body.put("weekdays", list);
                }
                var params = new LinkedHashMap<String, Object>();
                String codes = args.getString("codes");
                if (codes != null && !codes.isBlank()) params.put("codes", codes);
                Integer days = args.getInt("days");
                if (days != null) params.put("days", days);
                Integer noteLimit = args.getInt("noteLimit");
                if (noteLimit != null) params.put("noteLimit", noteLimit);
                body.put("params", params);
                try {
                    var created = store.create(JsonUtils.parseObject(JsonUtils.toJson(body)));
                    return JsonUtils.toJson(created)
                        + "\n已创建。定时执行结果会写到 /api/reports/{id} 并推送通知；"
                        + "可用 run_research_task 先试跑一次。";
                } catch (IllegalArgumentException e) {
                    return "创建失败: " + e.getMessage();
                } catch (Exception e) {
                    return "创建失败: " + e.getMessage();
                }
            })
            .build();
    }

    private ToolDef setEnabledTool() {
        return ToolDef.builder("set_research_task_enabled")
            .description("暂停或恢复一个定时研究任务（写；本地可逆）。enabled=false 暂停，true 恢复。")
            .param("id", "任务 id（来自 list_research_tasks）")
            .param("enabled", "boolean", true, "true=启用，false=暂停")
            .timeoutMs(10_000)
            .executor(args -> {
                String id = args != null ? args.getString("id") : null;
                Boolean enabled = args != null ? args.getBoolean("enabled") : null;
                if (id == null || id.isBlank()) return "id 参数缺失";
                if (enabled == null) return "enabled 参数缺失（true/false）";
                try {
                    var updated = store.update(id, JsonUtils.parseObject(
                        "{\"enabled\":" + enabled + "}"));
                    return JsonUtils.toJson(updated);
                } catch (IllegalArgumentException e) {
                    return "更新失败: " + e.getMessage();
                }
            })
            .build();
    }

    private ToolDef runTool() {
        return ToolDef.builder("run_research_task")
            .description("手动试跑一次定时研究任务（写；需用户明确要求）。立即执行并把结果写到报告，"
                + "不占用当天的定时执行机会；同一任务在执行中会被拒绝。")
            .param("id", "任务 id（来自 list_research_tasks）")
            .timeoutMs(120_000)
            .executor(args -> {
                String id = args != null ? args.getString("id") : null;
                if (id == null || id.isBlank()) return "id 参数缺失";
                Map<String, Object> task = null;
                for (var t : store.list())
                    if (id.equals(String.valueOf(t.get("id")))) { task = t; break; }
                if (task == null) return "任务不存在: " + id;
                if (!runner.begin(id))
                    return "该任务正在执行中，请稍后再试（定时任务与手动试跑共用单飞锁）";
                try {
                    store.markManualRunning(id);
                    var outcome = runner.run(task);
                    store.markFinished(id,
                        String.valueOf(outcome.get("status")),
                        (String) outcome.get("error"),
                        (String) outcome.get("reportId"),
                        (String) outcome.get("reportUrl"),
                        ((Number) outcome.get("elapsedMs")).longValue());
                    return JsonUtils.toJson(outcome)
                        + "\n（手动试跑不占用当天定时执行）";
                } catch (Exception e) {
                    store.markFinished(id, "failed", e.getMessage(), null, null, 0);
                    return "试跑失败: " + e.getMessage();
                } finally {
                    runner.end(id);
                }
            })
            .build();
    }

    private ToolDef renameTool() {
        return ToolDef.builder("rename_research_task")
            .description("给定时研究任务改名（写；本地可逆，名称必须唯一）。"
                + "只改名称，不改时间/参数/启用状态。")
            .param("id", "任务 id（来自 list_research_tasks）")
            .param("name", "新名称（≤60 字，不能与其它任务重名）")
            .timeoutMs(10_000)
            .executor(args -> {
                String id = args != null ? args.getString("id") : null;
                String name = args != null ? args.getString("name") : null;
                if (id == null || id.isBlank()) return "id 参数缺失";
                if (name == null || name.isBlank()) return "name 参数缺失";
                var body = new LinkedHashMap<String, Object>();
                body.put("name", name);
                try {
                    var updated = store.update(id, JsonUtils.parseObject(JsonUtils.toJson(body)));
                    return JsonUtils.toJson(updated);
                } catch (IllegalArgumentException e) {
                    return "改名失败: " + e.getMessage();
                }
            })
            .build();
    }

    private ToolDef deleteTool() {
        return ToolDef.builder("delete_research_task")
            .description("删除一个定时研究任务（写；删除后不可恢复，需用户明确要求）。"
                + "正在执行中的任务会拒绝删除。")
            .param("id", "任务 id（来自 list_research_tasks）")
            .timeoutMs(10_000)
            .executor(args -> {
                String id = args != null ? args.getString("id") : null;
                if (id == null || id.isBlank()) return "id 参数缺失";
                if (runner.isActive(id))
                    return "该任务正在执行中，请等执行结束或先暂停后再删除";
                try {
                    if (!store.delete(id)) return "任务不存在: " + id;
                    return JsonUtils.toJson(Map.of("deleted", id));
                } catch (Exception e) {
                    return "删除失败: " + e.getMessage();
                }
            })
            .build();
    }

    private static void copy(Map<String, Object> from, Map<String, Object> to, String key) {
        Object v = from.get(key);
        if (v != null) to.put(key, v);
    }
}
