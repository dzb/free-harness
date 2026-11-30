package com.jujin.harness.app.scheduler;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 用户自定义研究任务 — 叠加在固定 {@link SchedulerPlan} 之上的独立层。
 *
 * <p><b>只定义"要定期做什么"，不负责执行</b>：本层只做存储与 API；执行器（到点调用
 * 只读任务、固定预算、结果出口）是后续独立一步。这样先前的固定维护任务保持不动，
 * 用户任务也不可能借本层获得任意工具权限。
 *
 * <p>边界（有意收窄）：
 * <ul>
 *   <li>{@link #KINDS} 只放只读任务类型（当前仅 {@code brief}）；</li>
 *   <li>任务只存结构化参数，不存工具名/自由 prompt；</li>
 *   <li>最多 {@value #MAX_TASKS} 条、名称唯一，避免无界增长；</li>
 *   <li>落 {@code $HARNESS_DATA_DIR/schedules/research-tasks.json}（AtomicWrite）。</li>
 * </ul>
 */
public final class ResearchScheduleStore {

    public static final int MAX_TASKS = 20;
    private static final java.util.regex.Pattern TIME =
        java.util.regex.Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");

    /** 只读任务白名单：id → 说明。加类型必须先有对应的只读执行实现。 */
    private static final Map<String, String> KINDS = Map.of(
        "brief", "生成研究简报（自选/诊断/thesis/催化/笔记汇总，只读）"
    );

    private final Path file;

    @com.jujin.freeway.ioc.annotation.Inject
    public ResearchScheduleStore() {
        this(DataLayout.dataRoot().resolve("schedules/research-tasks.json"));
    }

    /** 单测构造。 */
    public ResearchScheduleStore(Path file) {
        this.file = file;
    }

    public synchronized List<Map<String, Object>> list() {
        return read();
    }

    public synchronized Map<String, Object> create(JsonObject body) {
        var tasks = read();
        if (tasks.size() >= MAX_TASKS)
            throw new IllegalArgumentException("自定义任务已达上限 " + MAX_TASKS + " 条");
        var task = validate(body, null);
        if (tasks.stream().anyMatch(t -> String.valueOf(t.get("name")).equals(task.get("name"))))
            throw new IllegalArgumentException("任务名已存在: " + task.get("name"));
        String now = Instant.now().toString();
        task.put("id", "rt_" + UUID.randomUUID().toString().substring(0, 8));
        task.put("createdAt", now);
        task.put("updatedAt", now);
        task.put("lastStatus", "never");
        tasks.add(task);
        write(tasks);
        return task;
    }

    public synchronized Map<String, Object> update(String id, JsonObject body) {
        var tasks = read();
        int idx = indexOf(tasks, id);
        if (idx < 0) throw new IllegalArgumentException("任务不存在: " + id);
        var merged = new LinkedHashMap<>(tasks.get(idx));
        var validated = validate(body, merged);
        if (!String.valueOf(tasks.get(idx).get("name")).equals(validated.get("name"))
            && tasks.stream().anyMatch(t -> !t.get("id").equals(id)
                && String.valueOf(t.get("name")).equals(validated.get("name"))))
            throw new IllegalArgumentException("任务名已存在: " + validated.get("name"));
        validated.put("id", id);
        validated.put("createdAt", tasks.get(idx).get("createdAt"));
        // 运行记录不属于可编辑配置：PATCH 不得把历史抹掉
        for (var e : tasks.get(idx).entrySet())
            if (e.getKey().startsWith("last")) validated.put(e.getKey(), e.getValue());
        validated.put("updatedAt", Instant.now().toString());
        tasks.set(idx, validated);
        write(tasks);
        return validated;
    }

    public synchronized boolean delete(String id) {
        var tasks = read();
        int idx = indexOf(tasks, id);
        if (idx < 0) return false;
        tasks.remove(idx);
        write(tasks);
        return true;
    }

    /** 开始执行：先落 {@code lastRunAt}（当天判重依据），再交给执行器。 */
    public synchronized void markRunning(String id) {
        var tasks = read();
        int idx = indexOf(tasks, id);
        if (idx < 0) return;
        var t = tasks.get(idx);
        t.put("lastRunAt", Instant.now().toString());
        t.put("lastStatus", "running");
        t.remove("lastError");
        write(tasks);
    }

    /**
     * 手动试跑开始：只记手动执行时间与状态，**不写 lastRunAt**——
     * 试跑不消耗当天的定时执行机会。定时与手动撞车由执行器的单飞锁拦住。
     */
    public synchronized void markManualRunning(String id) {
        var tasks = read();
        int idx = indexOf(tasks, id);
        if (idx < 0) return;
        var t = tasks.get(idx);
        t.put("lastManualRunAt", Instant.now().toString());
        t.put("lastStatus", "running");
        t.remove("lastError");
        write(tasks);
    }

    /** 执行结束：状态与产物指针落盘（失败也可见，不静默）。 */
    public synchronized void markFinished(String id, String status, String error,
                                          String reportId, String reportUrl, long elapsedMs) {
        var tasks = read();
        int idx = indexOf(tasks, id);
        if (idx < 0) return;
        var t = tasks.get(idx);
        t.put("lastStatus", status);
        t.put("lastDurationMs", elapsedMs);
        if (error != null && !error.isBlank()) t.put("lastError", error);
        else t.remove("lastError");
        if (reportId != null) t.put("lastReportId", reportId);
        if (reportUrl != null) t.put("lastReportUrl", reportUrl);
        write(tasks);
    }

    /** 进程重启把遗留的 running 标成 interrupted（避免永远显示在跑）。 */
    public synchronized void resetStaleRunning() {
        var tasks = read();
        boolean changed = false;
        for (var t : tasks) {
            if ("running".equals(String.valueOf(t.get("lastStatus")))) {
                t.put("lastStatus", "interrupted");
                t.put("lastError", "进程中断，本次执行未完成");
                changed = true;
            }
        }
        if (changed) write(tasks);
    }

    /** 白名单（API 返回给前端/agent，避免猜 kind）。 */
    public static List<Map<String, Object>> kinds() {
        var out = new ArrayList<Map<String, Object>>();
        for (var e : new java.util.TreeMap<>(KINDS).entrySet()) {
            out.add(Map.of("id", e.getKey(), "description", e.getValue(), "readOnly", true));
        }
        return out;
    }

    // ── 校验 ────────────────────────────────────────────────

    /**
     * 校验并归一化。{@code existing} 非空时为 PATCH：缺失字段沿用旧值。
     * 返回的 map 不含 id/createdAt（由调用方补）。
     */
    private static Map<String, Object> validate(JsonObject body, Map<String, Object> existing) {
        if (body == null) throw new IllegalArgumentException("请求体缺失");
        var out = new LinkedHashMap<String, Object>();

        String name = str(body, "name");
        if (name == null) name = existing != null ? String.valueOf(existing.get("name")) : null;
        if (name == null || name.isBlank()) throw new IllegalArgumentException("name 必填");
        name = name.strip();
        if (name.length() > 60) throw new IllegalArgumentException("name 不能超过 60 字");
        out.put("name", name);

        String kind = str(body, "kind");
        if (kind == null) kind = existing != null ? String.valueOf(existing.get("kind")) : null;
        if (kind == null || !KINDS.containsKey(kind))
            throw new IllegalArgumentException("kind 必须是只读白名单之一: " + KINDS.keySet());
        out.put("kind", kind);

        String time = str(body, "time");
        if (time == null) time = existing != null ? String.valueOf(existing.get("time")) : null;
        if (time == null || !TIME.matcher(time.strip()).matches())
            throw new IllegalArgumentException("time 必须是 HH:mm（00:00–23:59）");
        out.put("time", time.strip());

        List<Integer> weekdays;
        if (body.getArray("weekdays") != null) {
            weekdays = parseWeekdays(body.getArray("weekdays"));
        } else if (existing != null && existing.get("weekdays") instanceof List<?> l) {
            weekdays = l.stream().map(o -> ((Number) o).intValue()).toList();
        } else {
            weekdays = List.of(1, 2, 3, 4, 5);   // 默认工作日
        }
        out.put("weekdays", weekdays);

        boolean enabled;
        if (body.get("enabled") instanceof Boolean b) enabled = b;
        else enabled = existing == null || Boolean.TRUE.equals(existing.get("enabled"));
        out.put("enabled", enabled);

        Object rawParams = body.get("params");
        if (rawParams == null && existing != null) rawParams = existing.get("params");
        out.put("params", validateParams(kind, rawParams));
        return out;
    }

    private static List<Integer> parseWeekdays(com.jujin.freeway.commons.json.JsonArray arr) {
        var set = new LinkedHashSet<Integer>();
        for (int i = 0; i < arr.size(); i++) {
            Integer d = arr.getInt(i);
            if (d == null || d < 1 || d > 7)
                throw new IllegalArgumentException("weekdays 取值 1–7（周一=1，周日=7）");
            set.add(d);
        }
        if (set.isEmpty()) throw new IllegalArgumentException("weekdays 不能为空");
        var out = new ArrayList<>(set);
        out.sort(Integer::compareTo);
        return out;
    }

    /** 参数按任务类型校验并归一化——只保留该类型认识的字段。 */
    private static Map<String, Object> validateParams(String kind, Object raw) {
        var out = new LinkedHashMap<String, Object>();
        if ("brief".equals(kind)) {
            var codes = new ArrayList<String>();
            Object rawCodes = param(raw, "codes");
            if (rawCodes != null) {
                if (rawCodes instanceof String s) {
                    for (String part : s.split(",")) {
                        String v = part.strip();
                        if (!v.isEmpty()) codes.add(v);
                    }
                } else if (rawCodes instanceof com.jujin.freeway.commons.json.JsonArray arr) {
                    for (int i = 0; i < arr.size(); i++) {
                        String v = arr.getString(i);
                        if (v != null && !v.isBlank()) codes.add(v.strip());
                    }
                } else if (rawCodes instanceof List<?> list) {
                    for (Object o : list)
                        if (o != null && !String.valueOf(o).isBlank())
                            codes.add(String.valueOf(o).strip());
                } else {
                    throw new IllegalArgumentException("params.codes 需为逗号分隔字符串或数组");
                }
            }
            if (codes.size() > 20) throw new IllegalArgumentException("params.codes 最多 20 只");
            for (String c : codes)
                if (!c.matches("\\d{6}"))
                    throw new IllegalArgumentException("非法股票代码: " + c);
            int days = intField(raw, "days", 7, 1, 60);
            int noteLimit = intField(raw, "noteLimit", 5, 0, 20);
            out.put("codes", codes);
            out.put("days", days);
            out.put("noteLimit", noteLimit);
        }
        return out;
    }

    /** 参数既可能来自请求体（JsonObject），也可能来自已存任务（Map）。 */
    private static Object param(Object raw, String key) {
        if (raw instanceof JsonObject o) return o.get(key);
        if (raw instanceof Map<?, ?> m) return m.get(key);
        return null;
    }

    private static int intField(Object raw, String key, int def, int min, int max) {
        Object v = param(raw, key);
        if (v == null) return def;
        int n;
        try {
            n = v instanceof Number num ? num.intValue() : Integer.parseInt(String.valueOf(v));
        } catch (Exception e) {
            throw new IllegalArgumentException("params." + key + " 必须是整数");
        }
        if (n < min || n > max)
            throw new IllegalArgumentException("params." + key + " 取值 " + min + "–" + max);
        return n;
    }

    private static String str(JsonObject body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    // ── 持久化 ──────────────────────────────────────────────

    private List<Map<String, Object>> read() {
        var out = new ArrayList<Map<String, Object>>();
        if (!Files.isRegularFile(file)) return out;
        try {
            var root = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (root == null) return out;
            var arr = root.getArray("tasks");
            if (arr == null) return out;
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                if (o != null) out.add(new LinkedHashMap<>(o.toMap()));
            }
        } catch (Exception ignored) { }
        return out;
    }

    private void write(List<Map<String, Object>> tasks) {
        try {
            var root = new LinkedHashMap<String, Object>();
            root.put("version", 1);
            root.put("tasks", tasks);
            AtomicWrite.write(file, JsonUtils.toJson(root));
        } catch (Exception e) {
            throw new IllegalStateException("保存自定义任务失败: " + e.getMessage(), e);
        }
    }

    private static int indexOf(List<Map<String, Object>> tasks, String id) {
        for (int i = 0; i < tasks.size(); i++)
            if (id != null && id.equals(String.valueOf(tasks.get(i).get("id")))) return i;
        return -1;
    }
}
