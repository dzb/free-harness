package com.jujin.harness.app.scheduler;

import com.jujin.harness.market.TimeUtils;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * 每日任务计划表 + 墙钟判定（纯逻辑，无调度器依赖）。
 *
 * <p><b>为什么按墙钟比对</b>（2026-11-23 事故）：此前用
 * {@code ScheduledThreadPoolExecutor.schedule(delay)}，延迟基于 {@code System.nanoTime()}
 * （Linux {@code CLOCK_MONOTONIC}）——系统休眠期间不前进。14:39 合盖、晚上唤醒后，
 * 15:30 的采集被排到墙钟 20:35（迟到 5 小时），当天所有每日任务整体顺延。
 *
 * <p>新模型：调度线程每 30 秒 tick 一次，用 {@link #shouldRunNow} 做纯墙钟判断
 * （「今天这个点已过」且「今天还没跑过」就补跑），休眠唤醒后 ≤30s 内自动补上。
 *
 * <p>{@code lastRunAt} 的"今天"一律按 **CN 日期**折算（跨零点运行、主机非 CN 时区都成立）。
 */
public final class SchedulerPlan {

    private SchedulerPlan() {}

    /** 一条每日任务：名字 + 当天目标时刻。 */
    public record DailyTask(String name, LocalTime at) {}

    /** 每日任务表 —— **按当天时刻顺序**排列（补跑也按这个顺序提交，避免乱序抢跑）。 */
    public static final List<DailyTask> DAILY = List.of(
        new DailyTask("cleanup", LocalTime.of(4, 0)),
        new DailyTask("auto_reflect", LocalTime.of(6, 0)),
        new DailyTask("invalidation_check", LocalTime.of(6, 30)),
        new DailyTask("pre_market", LocalTime.of(9, 0)),
        new DailyTask("data_collect", LocalTime.of(15, 30)),
        new DailyTask("auto_diag", LocalTime.of(17, 0)),
        new DailyTask("batch_score", LocalTime.of(20, 30)),
        new DailyTask("tool_health", LocalTime.of(22, 0)));

    /** name → 目标时刻（供结构化状态工具复用，避免计划表两处维护）。 */
    public static Map<String, LocalTime> dailyMap() {
        var m = new LinkedHashMap<String, LocalTime>();
        for (var t : DAILY) m.put(t.name(), t.at());
        return Map.copyOf(m);
    }

    /**
     * 当前 tick 是否该执行某每日任务。
     *
     * @param nowCn            当前 CN 墙钟（日期 + 时刻）
     * @param targetHour       目标小时
     * @param targetMinute     目标分钟
     * @param lastRunAtMillis  上次开始执行的 epoch 毫秒（0 = 从未跑过）
     * @return true = 今天已过点且今天还没跑过（含启动即错过、休眠醒来补跑）
     */
    public static boolean shouldRunNow(LocalDateTime nowCn, int targetHour, int targetMinute,
                                       long lastRunAtMillis) {
        return shouldRunNow(nowCn, LocalTime.of(targetHour, targetMinute), lastRunAtMillis);
    }

    /** {@link #shouldRunNow(LocalDateTime, int, int, long)} 的 LocalTime 版本。 */
    public static boolean shouldRunNow(LocalDateTime nowCn, LocalTime target, long lastRunAtMillis) {
        if (nowCn.toLocalTime().isBefore(target)) return false;
        return !ranToday(lastRunAtMillis, nowCn.toLocalDate());
    }

    /** lastRunAt 的 CN 日期是否是 {@code today}（跨零点仍按 CN 日历算）。 */
    public static boolean ranToday(long lastRunAtMillis, LocalDate today) {
        if (lastRunAtMillis <= 0) return false;
        return Instant.ofEpochMilli(lastRunAtMillis).atZone(TimeUtils.CN_ZONE).toLocalDate()
            .equals(today);
    }

    /**
     * 当前 tick 应该补跑的任务名（**按时刻顺序**）。纯函数：tick 与单测共用。
     *
     * <p>典型场景：应用 20:00 启动 → 返回 cleanup/auto_reflect/invalidation_check/
     * pre_market/data_collect/auto_diag（batch_score 20:30 还没到点）；休眠到 20:45 醒来 →
     * 七个全返回，由单线程执行器顺序跑完，不会并发轰炸。
     */
    public static List<String> dueTasks(LocalDateTime nowCn, ToLongFunction<String> lastRunAt) {
        var out = new ArrayList<String>();
        for (var t : DAILY) {
            if (shouldRunNow(nowCn, t.at(), lastRunAt.applyAsLong(t.name()))) out.add(t.name());
        }
        return out;
    }

    /**
     * `/api/scheduler/status` 的单任务可读文案：
     * {@code "<上次状态> · next HH:mm (今天|明天|今天待补跑)"}。
     *
     * <p>{@code next} 指**下一次自动执行**：今天已经跑过（含手动 trigger）就到明天；
     * 已过点还没跑则是"今天待补跑"（下一个 tick ≤30s 内提交）。
     */
    public static String statusLine(String lastStatus, LocalDateTime nowCn, LocalTime target,
                                    long lastRunAtMillis, boolean running) {
        String head;
        if (running) {
            head = lastStatus != null && lastStatus.startsWith("queued") ? "排队中" : "运行中";
        } else {
            head = lastStatus == null || lastStatus.isBlank() ? "未运行" : lastStatus;
        }
        return head + " · " + nextLabel(nowCn, target, lastRunAtMillis);
    }

    /** {@code next HH:mm (今天|明天|今天待补跑)}；语义见 {@link #statusLine}。 */
    public static String nextLabel(LocalDateTime nowCn, LocalTime target, long lastRunAtMillis) {
        String hm = hhmm(target);
        if (ranToday(lastRunAtMillis, nowCn.toLocalDate())) {
            return "next " + hm + " (明天 · 今天已跑)";
        }
        if (!nowCn.toLocalTime().isBefore(target)) {
            return "next " + hm + " (今天待补跑)";
        }
        return "next " + hm + " (今天)";
    }

    /** HH:mm。 */
    public static String hhmm(LocalTime t) {
        return String.format("%02d:%02d", t.getHour(), t.getMinute());
    }

    /** 当前 CN 墙钟。 */
    public static LocalDateTime nowCn() {
        return LocalDateTime.now(TimeUtils.CN_ZONE);
    }
}
