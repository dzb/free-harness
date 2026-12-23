package com.jujin.harness.app.scheduler;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.tool.ToolReply;
import com.jujin.harness.agent.tool.ToolRuntime;
import com.jujin.harness.app.research.ReportStore;
import com.jujin.harness.infra.notification.WebhookClient;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.AccountStore;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自定义研究任务的执行器 — 只跑白名单只读任务，固定预算，结果固定出口。
 *
 * <p>本类只负责"拿到任务后怎么安全地跑一次"；何时触发、互斥、状态落盘在
 * {@code SchedulerModule.tick} 与 {@link ResearchScheduleStore}。
 *
 * <p>边界：
 * <ul>
 *   <li>任务类型白名单（{@link ResearchScheduleStore#kinds()}）当前仅 {@code brief}；</li>
 *   <li>固定工具面（只选 {@code brief} 能力）+ 工具自身 30s 超时，不接 LLM；</li>
 *   <li>结果固定出口：报告文件 + {@link WebhookClient}（未配置通道则静默跳过）；</li>
 *   <li>失败不抛出——返回 failed 结果并推送失败通知，由调度层落盘。</li>
 * </ul>
 */
public final class ResearchScheduleRunner {

    static final String BRIEF_TOOL = "get_research_brief";
    private static final AgentSpec SPEC =
        AgentSpec.of("scheduled-research", "定时研究", List.of("brief"),
            "按用户计划生成研究简报", "生成一份可读简报");
    private static final int REPORT_MAX_CHARS = 50_000;
    private static final int NOTIFY_MAX_CHARS = 500;

    private final ResearchScheduleStore store;
    private final AbilityRegistry abilities;
    private final ToolRuntime toolRuntime;
    private final ReportStore reports;
    private final WebhookClient webhook;

    /** 进程内在跑的任务 id — 定时执行与手动试跑共用同一把单飞锁。 */
    private final java.util.Set<String> active = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @com.jujin.freeway.ioc.annotation.Inject
    public ResearchScheduleRunner(ResearchScheduleStore store, AbilityRegistry abilities,
                                  ToolRuntime toolRuntime, ReportStore reports,
                                  WebhookClient webhook) {
        this.store = store;
        this.abilities = abilities;
        this.toolRuntime = toolRuntime;
        this.reports = reports;
        this.webhook = webhook;
    }

    /** 单飞锁：同一任务同一时刻只允许一个执行（定时/手动共享）。 */
    public boolean begin(String id) {
        return id != null && active.add(id);
    }

    public void end(String id) {
        if (id != null) active.remove(id);
    }

    /** 是否正在执行（删除前检查；不改变锁状态）。 */
    public boolean isActive(String id) {
        return id != null && active.contains(id);
    }

    /** 到点且今天未跑的任务（按 store 顺序）。 */
    public List<Map<String, Object>> dueTasks(LocalDateTime nowCn) {
        var out = new ArrayList<Map<String, Object>>();
        for (var task : store.list())
            if (isDue(task, nowCn)) out.add(task);
        return out;
    }

    /**
     * 是否到点：启用 + 星期匹配 + 时间已过 + 今天没跑过。
     *
     * <p>用 CN 时区判断"今天"（与业务日期一致）；lastRunAt 解析失败视为未跑。
     */
    static boolean isDue(Map<String, Object> task, LocalDateTime nowCn) {
        if (!Boolean.TRUE.equals(task.get("enabled"))) return false;
        Object days = task.get("weekdays");
        if (!(days instanceof List<?> list)
            || !list.contains(nowCn.getDayOfWeek().getValue())) return false;
        try {
            LocalTime t = LocalTime.parse(String.valueOf(task.get("time")));
            if (nowCn.toLocalTime().isBefore(t)) return false;
        } catch (Exception e) {
            return false;
        }
        Object last = task.get("lastRunAt");
        if (last != null && !String.valueOf(last).isBlank()) {
            try {
                var lastDate = Instant.parse(String.valueOf(last))
                    .atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
                if (lastDate.equals(nowCn.toLocalDate())) return false;
            } catch (Exception ignored) { }
        }
        return true;
    }

    /** 执行一次；永不抛出（失败也返回结构化结果）。 */
    public Map<String, Object> run(Map<String, Object> task) {
        long t0 = System.currentTimeMillis();
        String name = String.valueOf(task.get("name"));
        try {
            String text = execute(task);
            String title = name + " " + TimeUtils.nowCn();
            var saved = reports.save(null, title, text);
            String url = String.valueOf(saved.get("url"));
            String reportId = String.valueOf(saved.get("id"));
            if (webhook != null) {
                webhook.send("[研究任务] " + name + "\n" + truncate(text, NOTIFY_MAX_CHARS)
                    + "\n报告: " + url);
            }
            return outcome("ok", null, reportId, url, System.currentTimeMillis() - t0);
        } catch (Exception e) {
            String error = DataUtils.errorMessage(e);
            if (webhook != null) webhook.send("[研究任务失败] " + name + "\n" + error);
            return outcome("failed", error, null, null, System.currentTimeMillis() - t0);
        }
    }

    /** 固定工具面 + 固定预算；未知任务类型直接拒绝。 */
    private String execute(Map<String, Object> task) {
        String kind = String.valueOf(task.get("kind"));
        if (!"brief".equals(kind))
            throw new IllegalStateException("不支持的任务类型: " + kind);
        var face = abilities.resolve(SPEC,
            Ability.Bindings.of(Map.of("account", AccountStore.DEFAULT_ID,
                "userId", "scheduled-research")));
        var tool = face.tool(BRIEF_TOOL);
        if (tool == null) throw new IllegalStateException("能力池缺少 " + BRIEF_TOOL);
        JsonObject args;
        Object params = task.get("params");
        args = params instanceof Map<?, ?> m
            ? JsonUtils.parseObject(JsonUtils.toJson(m)) : JsonUtils.parseObject("{}");
        ToolReply reply;
        try (var runScope = toolRuntime.beginRun()) {
            reply = toolRuntime.dispatchReply(face, BRIEF_TOOL, args);
        }
        String text = reply != null ? reply.text() : null;
        if (reply == null || !reply.ok() || text == null || text.isBlank())
            throw new IllegalStateException("简报生成失败"
                + (reply != null && text != null && !text.isBlank() ? ": " + truncate(text, 120) : ""));
        return truncate(text, REPORT_MAX_CHARS);
    }

    private static Map<String, Object> outcome(String status, String error, String reportId,
                                               String url, long elapsedMs) {
        var m = new LinkedHashMap<String, Object>();
        m.put("status", status);
        if (error != null) m.put("error", error);
        if (reportId != null) m.put("reportId", reportId);
        if (url != null) m.put("reportUrl", url);
        m.put("elapsedMs", elapsedMs);
        return m;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.strip();
        return t.length() <= max ? t : t.substring(0, max) + "\n…（已截断）";
    }
}
