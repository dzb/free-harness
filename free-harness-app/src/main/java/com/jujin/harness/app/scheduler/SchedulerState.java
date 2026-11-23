package com.jujin.harness.app.scheduler;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 调度状态单一所有者（审计 2026-11-19 F3）——此前 {@code taskStatus}/{@code lastRunAt}/
 * {@code RUNNING} 是 SchedulerModule 上的静态可变表：无生命周期所有者、容器 stop 不清理、
 * 同 JVM 多容器（测试）互相污染。本类是 IoC singleton，随容器创建/关闭。
 *
 * <p>语义不变：
 * <ul>
 *   <li>per-task 互斥（定时与手动 trigger 共用 {@link #beginTask}——同名任务绝不双跑）；</li>
 *   <li>状态文件 temp+rename 原子写（调度线程与 trigger 线程并发不撕裂）；</li>
 *   <li>lastRunAt 持久化是启动自愈判据（写失败必须留痕）。</li>
 * </ul>
 */
public final class SchedulerState {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerState.class);

    /** 任务展示态（status 路由 + 状态文件）。 */
    private final Map<String, String> taskStatus = new ConcurrentHashMap<>();
    /** 各任务上次开始执行的时间戳（启动自愈判据；与展示态分离）。 */
    private final Map<String, Long> lastRunAt = new ConcurrentHashMap<>();
    /** per-task 互斥表 — 定时与手动 trigger 共用。 */
    private final ConcurrentHashMap<String, Boolean> running = new ConcurrentHashMap<>();

    private final Object stateLock = new Object();
    private volatile Path stateFile;

    /** 该任务当前是否在执行（只读观察——get_scheduler_status 用）。 */
    public boolean isRunning(String name) {
        return running.containsKey(name);
    }

    /** 领取任务执行权；false = 同名任务已在运行。 */
    public boolean beginTask(String name) {
        return running.putIfAbsent(name, Boolean.TRUE) == null;
    }

    /** 释放任务执行权。 */
    public void endTask(String name) {
        running.remove(name);
    }

    /** 记录任务展示态。 */
    public void putStatus(String name, String status) {
        taskStatus.put(name, status);
    }

    /** 状态路由的快照（插入序保持）。 */
    public LinkedHashMap<String, String> statusSnapshot() {
        return new LinkedHashMap<>(taskStatus);
    }

    /**
     * {@code /api/scheduler/status} 的可读视图：每个每日任务显示
     * {@code <上次状态> · next HH:mm (今天|明天 · 今天已跑|今天待补跑)}，用**当前墙钟**
     * 现算 —— 旧实现把启动时的 "scheduled in 139 min" 一直挂在状态里，之后永不更新，
     * 显示的时间与实际触发完全脱节（2026-11-23 事故的可见性问题之一）。
     *
     * <p>顺序：内部键 → 七个每日任务（时刻顺序）→ 心跳 → 其它已知任务（如手动专用）。
     */
    public LinkedHashMap<String, String> readableSnapshot(LocalDateTime nowCn) {
        var out = new LinkedHashMap<String, String>();
        out.put("_status", taskStatus.getOrDefault("_status", "unknown"));
        if (taskStatus.get("_since") != null) out.put("_since", taskStatus.get("_since"));
        for (var t : SchedulerPlan.DAILY) {
            out.put(t.name(), SchedulerPlan.statusLine(taskStatus.get(t.name()), nowCn,
                t.at(), lastRunAt(t.name()), isRunning(t.name())));
        }
        out.put("agent_heartbeat", taskStatus.getOrDefault("agent_heartbeat", "未运行"));
        // 手动专用/历史任务（run_backtest 等）：出现过才列，避免编造未声明的时间表；
        // 非白名单键（trigger 拼错残留）一律不暴露
        for (var e : taskStatus.entrySet()) {
            if (e.getKey().startsWith("_") || out.containsKey(e.getKey())) continue;
            if (!isKnownTask(e.getKey())) continue;
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    /** 标记任务开始（启动自愈判据）。 */
    public void markRun(String name, long atMs) {
        lastRunAt.put(name, atMs);
    }

    /** 上次执行时间（0 = 从未跑过）。 */
    public long lastRunAt(String name) {
        return lastRunAt.getOrDefault(name, 0L);
    }

    /** 容器启动：状态文件定位 + 恢复上次状态。 */
    public void attach(Path file) {
        this.stateFile = file;
        loadState();
    }

    /** 运行时状态落盘（原子写；失败留痕——自愈判据不能静默退化）。 */
    public void saveState() {
        var file = stateFile;
        if (file == null) return;
        synchronized (stateLock) {
            try {
                var root = new LinkedHashMap<String, Object>();
                root.put("status", new LinkedHashMap<>(taskStatus));
                root.put("lastRunAt", new LinkedHashMap<>(lastRunAt));
                AtomicWrite.write(file, JsonUtils.toJson(root));
            } catch (Exception e) {
                // 轮次 3 修复 M3：写失败静默 = lastRunAt 持久化退化且无痕，重启自愈判据失效
                LOG.warn("[scheduler] saveState failed ({}): {}", file, e.getMessage());
            }
        }
    }

    private void loadState() {
        try {
            if (Files.exists(stateFile)) {
                var obj = JsonUtils.parseObject(Files.readString(stateFile));
                if (obj == null) return;
                // 新格式：{status:{...}, lastRunAt:{...}}；兼容旧格式（平铺 status 串）
                // 结构键兜底跳过：旧版本曾把根上的 lastRunAt 整段当任务名塞进 status
                //（实测：taskStatus["lastRunAt"] = "{\"data_collect\":1794456636230}"），
                // 会以"任务"形态漏进 /api/scheduler/status 与 agent 工具——载入即自愈。
                var statusObj = obj.getObject("status");
                if (statusObj != null) {
                    for (String k : statusObj.keySet()) {
                        if (!isKeepableStatusKey(k)) continue;
                        String v = statusObj.getString(k);
                        if (v != null && !looksLikeJsonObject(v)) taskStatus.put(k, v);
                    }
                } else {
                    for (String k : obj.keySet()) {
                        if (!isKeepableStatusKey(k)) continue;
                        String v = obj.getString(k);
                        if (v != null && !looksLikeJsonObject(v)) taskStatus.put(k, v);
                    }
                }
                var lra = obj.getObject("lastRunAt");
                if (lra != null) {
                    for (String k : lra.keySet()) {
                        Long v = lra.getLong(k);
                        if (v != null) lastRunAt.put(k, v);
                    }
                }
            }
        } catch (Exception e) {
            // 轮次 3 修复 M3：状态文件损坏 = 静默 fresh start，需留痕
            LOG.warn("[scheduler] loadState failed — starting fresh: {}", e.getMessage());
        }
    }

    /**
     * 已知任务名（计划表 + 心跳 + 手动专用）。
     *
     * <p>与 {@code SchedulerModule.runTask} 的 switch 分支一一对应——手动 trigger 任意
     * 名字都会 putStatus（实测 {@code /api/scheduler/trigger/nonexistent} 把
     * {@code manual-error: Unknown task} 写成了任务状态，重启后被当成真任务返回）。
     * 载入与对外展示都以此白名单为准。
     */
    public static final java.util.Set<String> KNOWN_TASKS = java.util.Set.of(
        "data_collect", "auto_diag", "batch_score", "auto_reflect",
        "invalidation_check", "agent_heartbeat", "pre_market", "cleanup", "run_backtest");

    /** 该名字是否是已知任务（{@link #KNOWN_TASKS}）。 */
    public static boolean isKnownTask(String name) {
        return name != null && KNOWN_TASKS.contains(name);
    }

    /**
     * 载入时保留哪些状态键：内部键（{@code _status}/{@code _since}）与已知任务名。
     * 其余（结构键、trigger 拼错的任务名）一律丢弃——状态文件是脏数据的唯一入口。
     */
    private static boolean isKeepableStatusKey(String k) {
        if (k == null || k.isBlank()) return false;
        if (k.startsWith("_")) return true;
        return KNOWN_TASKS.contains(k);
    }

    /** 任务展示态永远是短文本；整段 JSON 只可能来自结构键被误当任务（见 loadState 注释）。 */
    private static boolean looksLikeJsonObject(String v) {
        String t = v.strip();
        return t.startsWith("{") && t.endsWith("}");
    }

    /** 容器关闭：清空互斥表与展示态（多容器/重启不再继承在途标记）。 */
    public void close() {
        synchronized (stateLock) {
            running.clear();
        }
    }
}
