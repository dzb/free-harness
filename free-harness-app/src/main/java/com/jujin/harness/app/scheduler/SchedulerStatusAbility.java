package com.jujin.harness.app.scheduler;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.TimeUtils;

import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * 调度状态（{@code get_scheduler_status}）— 只读，复用 {@link SchedulerState}。
 *
 * <p>{@code SchedulerState.statusSnapshot()} 是「任务名 → 展示态字符串」的扁平表；
 * 这里**精简成结构化形状**（不把整包塞回给模型）：每个任务的最近状态/上次执行/下次计划，
 * 心跳单列。下次执行时间按 {@link #SCHEDULE}（SchedulerModule 的每日计划）推算——
 * 调度器本身不持久化"下次几点"，避免工具编造精度。
 */
public final class SchedulerStatusAbility implements Ability {

    /** 每日计划表 — 单一真源在 {@link SchedulerPlan}（tick 与状态工具不再各维护一份）。 */
    static final Map<String, LocalTime> SCHEDULE = SchedulerPlan.dailyMap();

    /** 心跳周期（分钟）。 */
    static final int HEARTBEAT_MINUTES = 5;

    private final Supplier<Map<String, String>> statusOf;
    private final Function<String, Long> lastRunAtOf;
    private final Predicate<String> runningOf;

    @Inject
    public SchedulerStatusAbility(SchedulerState state) {
        this(state::statusSnapshot, state::lastRunAt, state::isRunning);
    }

    /** 单测用：注入假快照。 */
    static SchedulerStatusAbility withSources(Supplier<Map<String, String>> statusOf,
                                              Function<String, Long> lastRunAtOf,
                                              Predicate<String> runningOf) {
        return new SchedulerStatusAbility(statusOf, lastRunAtOf, runningOf);
    }

    private SchedulerStatusAbility(Supplier<Map<String, String>> statusOf,
                                   Function<String, Long> lastRunAtOf,
                                   Predicate<String> runningOf) {
        this.statusOf = statusOf;
        this.lastRunAtOf = lastRunAtOf;
        this.runningOf = runningOf;
    }

    @Override public String id() { return "scheduler-status"; }

    @Override public String title() { return "调度状态"; }

    @Override public String whenToUse() {
        return "用户问「定时任务跑到哪了 / 数据采集什么时候跑 / 调度正常吗」时读调度状态；只读。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("get_scheduler_status")
            .description("查看定时任务状态（**只读**）：每个任务最近一次状态/上次执行时间/下次计划时间"
                + "（下次时间按每日计划表推算；dueNow=true 表示今天已过点、正在补跑），以及心跳。"
                + "不要用日志或猜。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> JsonUtils.toJson(snapshot()))
            .build());
    }

    /** 结构化快照（纯逻辑，单测可直接调）。 */
    Map<String, Object> snapshot() {
        Map<String, String> status = statusOf != null ? statusOf.get() : Map.of();
        if (status == null) status = Map.of();
        LocalTime now = LocalTime.now(TimeUtils.CN_ZONE);

        var out = new LinkedHashMap<String, Object>();
        out.put("running", "running".equals(status.get("_status")));
        out.put("startedAt", status.get("_since"));

        var tasks = new ArrayList<Map<String, Object>>();
        Object heartbeat = null;
        for (var e : status.entrySet()) {
            String name = e.getKey();
            if (name.startsWith("_")) continue;
            // 防御：旧状态文件曾把根上的 lastRunAt 当任务名（值是一整段 JSON）。
            // 任务名必须是短标识、展示态必须是短文本——结构键一律不当任务暴露。
            if (!SchedulerState.isKnownTask(name)) continue;   // 只暴露计划表里的任务
            String st = e.getValue();
            if (st != null && st.strip().startsWith("{") && st.strip().endsWith("}")) continue;
            if ("agent_heartbeat".equals(name)) {
                var hb = task(name, st, now);
                hb.put("intervalMinutes", HEARTBEAT_MINUTES);
                heartbeat = hb;
                continue;
            }
            tasks.add(task(name, st, now));
        }
        out.put("tasks", tasks);
        if (heartbeat == null) {
            // 心跳还没跑过第一拍：仍给出周期与下次时间，lastStatus 为 null
            var hb = task("agent_heartbeat", null, now);
            hb.put("intervalMinutes", HEARTBEAT_MINUTES);
            heartbeat = hb;
        }
        out.put("heartbeat", heartbeat);
        return out;
    }

    private Map<String, Object> task(String name, String status, LocalTime now) {
        var m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("lastStatus", status);
        long last = lastRunAtOf != null ? lastRunAtOf.apply(name) : 0L;
        m.put("lastRunAt", last > 0 ? Instant.ofEpochMilli(last).toString() : null);
        m.put("nextRunAt", nextRunAt(name, now, last));
        // 已过点、今天还没跑 = 当前 tick 正在补跑（wall-clock 语义，2026-11-23）
        m.put("dueNow", dueNow(name, now, last));
        m.put("running", runningOf != null && runningOf.test(name));
        String err = errorOf(status);
        if (err != null) m.put("lastError", err);
        return m;
    }

    /** 下次计划槽位（纯日历；不知道今天是否已跑——保留给 2 参调用/旧语义）。 */
    static String nextRunAt(String name, LocalTime now) {
        return nextRunAt(name, now, 0L);
    }

    /**
     * 下次计划槽位：今天已跑过（含手动 trigger）→ 次日；否则未到点 → 今天、已过点 → 次日。
     * 已过点未跑的"正在补跑"由 {@link #dueNow} 单独表达，不篡改槽位语义。
     */
    static String nextRunAt(String name, LocalTime now, long lastRunAtMillis) {
        var today = java.time.LocalDate.now(TimeUtils.CN_ZONE);
        if ("agent_heartbeat".equals(name)) {
            return today.atTime(now).plusMinutes(HEARTBEAT_MINUTES).toString();
        }
        LocalTime at = SCHEDULE.get(name);
        if (at == null) return null;
        boolean ranToday = SchedulerPlan.ranToday(lastRunAtMillis, today);
        var date = (at.isAfter(now) && !ranToday) ? today : today.plusDays(1);
        return date.atTime(at).toString();
    }

    /** 今天已过点且今天还没跑（下一个 tick ≤30s 会补跑）。 */
    static boolean dueNow(String name, LocalTime now, long lastRunAtMillis) {
        LocalTime at = SCHEDULE.get(name);
        if (at == null) return false;
        return !now.isBefore(at)
            && !SchedulerPlan.ranToday(lastRunAtMillis,
                java.time.LocalDate.now(TimeUtils.CN_ZONE));
    }

    /** 从展示态里取错误信息（"error: X" / "manual-error: X"）。 */
    static String errorOf(String status) {
        if (status == null) return null;
        String s = status.strip();
        if (s.startsWith("error:")) return s.substring("error:".length()).strip();
        if (s.startsWith("manual-error:")) return s.substring("manual-error:".length()).strip();
        return null;
    }
}
