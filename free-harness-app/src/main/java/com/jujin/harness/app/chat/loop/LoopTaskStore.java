package com.jujin.harness.app.chat.loop;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 会话 Loop 存储：按会话分文件 {@code sessions/loops/{sessionId}.json}。
 *
 * <p>写入走 {@link AtomicWrite}；读侧惰性加载。{@code chat.session.persist=false}
 * 时纯内存（测试/无盘部署）。硬上限：每会话 {@value #MAX_PER_SESSION} 条、
 * 全局 {@value #MAX_GLOBAL} 条。
 *
 * <p><b>落盘失败不静默吞</b>：所有写操作先改内存、再落盘，落盘失败回滚内存并
 * 以 {@link Outcome#error()} 返回原因；调用方不得把失败当成成功。
 * {@link #apply} 在同一把锁内基于最新任务计算变更，供运行时做 read-modify-write
 * （finish/update），避免先读后写用旧值覆盖并发变更。
 */
public final class LoopTaskStore {

    private static final Logger LOG = LoggerFactory.getLogger(LoopTaskStore.class);

    public static final int MAX_PER_SESSION = 10;
    public static final int MAX_GLOBAL = 100;

    private static final Comparator<LoopTask> BY_CREATED = Comparator
        .comparingLong(LoopTask::createdAt)
        .thenComparing(LoopTask::id);

    /** 结果；error 为中文原因，null 表示成功。task 可为 null（如删除时任务本不存在）。 */
    public record Outcome(LoopTask task, String error) {
        public boolean ok() { return error == null; }
        static Outcome fail(String error) { return new Outcome(null, error); }
        static Outcome of(LoopTask task) { return new Outcome(task, null); }
    }

    private final Path dir;
    /** sessionId → (taskId → task)；所有读写都在 this 锁内。 */
    private final Map<String, Map<String, LoopTask>> tasks = new HashMap<>();
    private final Set<String> loaded = new HashSet<>();
    /**
     * 读取/解析失败的会话：本进程内拒绝一切写操作，避免用空表覆盖旧文件。
     * 属于进程内闭锁——修复文件后需重启（新实例）才恢复。
     */
    private final Set<String> loadFailed = new HashSet<>();

    public LoopTaskStore() {
        this.dir = null;
    }

    /** 测试/嵌入用：显式目录（同一落盘格式）。 */
    LoopTaskStore(Path dir) {
        this.dir = dir;
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public LoopTaskStore(@com.jujin.freeway.ioc.annotation.Symbol("${chat.session.persist:true}")
                         boolean persist) {
        this.dir = persist ? DataLayout.sessionsDir().resolve("loops") : null;
    }

    /** 某会话的任务，按创建时间升序；读取失败返回空（且该会话拒绝写）。 */
    public synchronized List<LoopTask> list(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return List.of();
        if (!ensureLoaded(sessionId)) return List.of();
        var m = tasks.get(sessionId);
        if (m == null || m.isEmpty()) return List.of();
        var out = new ArrayList<>(m.values());
        out.sort(BY_CREATED);
        return List.copyOf(out);
    }

    /** 某会话的一条任务；不存在返回 null。 */
    public synchronized LoopTask get(String sessionId, String taskId) {
        if (sessionId == null || taskId == null) return null;
        if (!ensureLoaded(sessionId)) return null;
        var m = tasks.get(sessionId);
        return m == null ? null : m.get(taskId);
    }

    /** 全部会话的任务（启动登记用）。 */
    public synchronized List<LoopTask> all() {
        ensureAllLoaded();
        var out = new ArrayList<LoopTask>();
        for (var m : tasks.values()) out.addAll(m.values());
        out.sort(BY_CREATED);
        return List.copyOf(out);
    }

    /** 新建；落盘失败回滚内存并返回错误。 */
    public synchronized Outcome create(LoopTask task) {
        if (task == null) return Outcome.fail("任务不能为空");
        if (!ensureLoaded(task.sessionId())) return Outcome.fail(loadFailure(task.sessionId()));
        var m = tasks.computeIfAbsent(task.sessionId(), k -> new HashMap<>());
        if (m.containsKey(task.id())) return Outcome.fail("任务 id 已存在: " + task.id());
        if (m.size() >= MAX_PER_SESSION)
            return Outcome.fail("每个会话最多 " + MAX_PER_SESSION + " 个 loop 任务");
        if (countAll() >= MAX_GLOBAL)
            return Outcome.fail("loop 任务总数已达全局上限 " + MAX_GLOBAL);
        m.put(task.id(), task);
        String error = save(task.sessionId());
        if (error != null) {
            m.remove(task.id());
            return Outcome.fail("落盘失败: " + error);
        }
        return Outcome.of(task);
    }

    /** 全量替换（保留 id/会话）；不存在或落盘失败返回错误（失败回滚）。 */
    public synchronized Outcome update(LoopTask task) {
        if (task == null) return Outcome.fail("任务不能为空");
        if (!ensureLoaded(task.sessionId())) return Outcome.fail(loadFailure(task.sessionId()));
        var m = tasks.get(task.sessionId());
        if (m == null || !m.containsKey(task.id()))
            return Outcome.fail("任务不存在: " + task.id());
        LoopTask previous = m.put(task.id(), task);
        String error = save(task.sessionId());
        if (error != null) {
            m.put(task.id(), previous);
            return Outcome.fail("落盘失败: " + error);
        }
        return Outcome.of(task);
    }

    /**
     * 在锁内基于最新任务做 read-modify-write；变更为 null/抛异常/落盘失败都返回错误，
     * 且不改动内存。
     */
    public synchronized Outcome apply(String sessionId, String taskId,
                                      UnaryOperator<LoopTask> mutator) {
        if (sessionId == null || taskId == null) return Outcome.fail("缺少会话或任务 id");
        if (mutator == null) return Outcome.fail("缺少变更函数");
        if (!ensureLoaded(sessionId)) return Outcome.fail(loadFailure(sessionId));
        LoopTask cur = get(sessionId, taskId);
        if (cur == null) return Outcome.fail("任务不存在: " + taskId);
        LoopTask next;
        try {
            next = mutator.apply(cur);
        } catch (RuntimeException e) {
            return Outcome.fail("任务变更失败: " + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()));
        }
        if (next == null) return Outcome.fail("任务变更返回空");
        if (!next.id().equals(cur.id()) || !next.sessionId().equals(cur.sessionId()))
            return Outcome.fail("变更不得修改任务 id 或会话");
        return update(next);
    }

    /** 删除；返回被删任务（不存在时 task=null 且无错误），落盘失败回滚并返回错误。 */
    public synchronized Outcome delete(String sessionId, String taskId) {
        if (sessionId == null || taskId == null) return new Outcome(null, null);
        if (!ensureLoaded(sessionId)) return Outcome.fail(loadFailure(sessionId));
        var m = tasks.get(sessionId);
        if (m == null) return new Outcome(null, null);
        LoopTask removed = m.remove(taskId);
        if (removed == null) return new Outcome(null, null);
        String error = save(sessionId);
        if (error != null) {
            m.put(taskId, removed);
            return Outcome.fail("落盘失败: " + error);
        }
        return Outcome.of(removed);
    }

    /** 标记开始执行（lastStatus=running, lastRunAt=now）。 */
    public synchronized Outcome markRunning(String sessionId, String taskId, long now) {
        return apply(sessionId, taskId, cur -> new LoopTask(cur.id(), cur.sessionId(),
            cur.prompt(), cur.intervalMs(), cur.nextRunAt(), cur.enabled(), cur.createdAt(),
            now, now, LoopTask.RUNNING, cur.lastError()));
    }

    /** 记录执行结果与下一次调度。 */
    public synchronized Outcome markFinished(String sessionId, String taskId, long lastRunAt,
                                             String status, String error,
                                             long nextRunAt, boolean enabled, long now) {
        return apply(sessionId, taskId, cur ->
            cur.withRun(lastRunAt, status, error, nextRunAt, enabled, now));
    }

    /** 扫描 loops 目录并把未加载的会话读进内存（全局上限判定必须看到所有文件）。 */
    private void ensureAllLoaded() {
        if (dir == null) return;
        try (var files = Files.list(dir)) {
            var names = files.filter(p -> p.getFileName().toString().endsWith(".json"))
                .map(p -> p.getFileName().toString())
                .toList();
            for (String name : names) {
                String sessionId = name.substring(0, name.length() - ".json".length());
                if (!ensureLoaded(sessionId)) {
                    // 读失败的会话不得当成空会话：跳过且绝不因 all() 触发覆盖写
                    LOG.warn("loop 会话 {} 读取失败，all() 跳过该会话", sessionId);
                }
            }
        } catch (IOException e) {
            LOG.warn("loops 目录扫描失败（忽略）: {}", e.getMessage());
        }
    }

    /**
     * 读取成功（或确认无文件）才置 loaded；读取/解析失败置 loadFailed 并返回 false，
     * 该会话此后拒绝一切写操作，避免用空表覆盖旧文件。
     */
    private boolean ensureLoaded(String sessionId) {
        if (dir == null || sessionId == null || sessionId.isBlank()) return true;
        if (loaded.contains(sessionId)) return true;
        Path f = file(sessionId);
        if (f == null) {
            // 非法会话 id：只驻内存，不落盘（与 persist=false 同语义，也不会越出 loops 目录）
            loaded.add(sessionId);
            return true;
        }
        if (loadFailed.contains(sessionId)) return false;   // 进程内闭锁，重启才恢复
        if (!Files.exists(f)) {
            loaded.add(sessionId);
            return true;
        }
        try {
            var root = JsonUtils.parseObject(Files.readString(f, StandardCharsets.UTF_8));
            var arr = root != null ? root.getArray("tasks") : null;
            var m = new HashMap<String, LoopTask>();
            if (arr != null) {
                for (int i = 0; i < arr.size(); i++) {
                    var o = arr.getObject(i);
                    if (o == null) {
                        LOG.warn("loop 会话 {} 第 {} 条任务为空（跳过）", sessionId, i);
                        continue;
                    }
                    try {
                        var task = LoopTask.fromJson(o);
                        if (task != null) m.put(task.id(), task);
                        else LOG.warn("loop 会话 {} 第 {} 条任务无法解析（跳过）", sessionId, i);
                    } catch (RuntimeException e) {
                        // 单条损坏只跳过该条；整文件读不出来才锁定会话
                        LOG.warn("loop 会话 {} 第 {} 条任务解析失败（跳过）: {}",
                            sessionId, i, e.getMessage());
                    }
                }
            }
            tasks.put(sessionId, m);
            loaded.add(sessionId);
            return true;
        } catch (Exception e) {
            tasks.remove(sessionId);   // 半份数据不保留，避免被后续写覆盖
            loadFailed.add(sessionId);
            LOG.warn("loop 文件 {} 读取失败，已锁定该会话（拒绝写入，需重启恢复）: {}",
                f, e.getMessage());
            return false;
        }
    }

    /** 读取失败会话的写操作错误文案。 */
    private static String loadFailure(String sessionId) {
        return "落盘失败：会话 " + sessionId + " 的 loop 文件读取失败，已拒绝写入以避免覆盖旧数据"
            + "（修复文件后需重启恢复）";
    }

    /**
     * 非法会话 id（含路径穿越）不落盘、只驻内存——与 {@code chat.session.persist=false}
     * 同语义，且保证绝不写出 loops 目录。真正的 IO 失败才返回错误。
     *
     * @return 错误原因；null = 落盘成功（或该任务本就只驻内存）
     */
    private String save(String sessionId) {
        if (dir == null) return null;
        Path f = file(sessionId);
        if (f == null) return null;
        try {
            var root = new java.util.LinkedHashMap<String, Object>();
            root.put("version", 1);
            var arr = new ArrayList<Map<String, Object>>();
            var m = tasks.get(sessionId);
            if (m != null) {
                var sorted = new ArrayList<>(m.values());
                sorted.sort(BY_CREATED);
                for (var t : sorted) arr.add(t.toMap());
            }
            root.put("tasks", arr);
            AtomicWrite.write(f, JsonUtils.toJson(root));
            return null;
        } catch (IOException e) {
            LOG.warn("loop 文件 {} 落盘失败: {}", f, e.getMessage());
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    private int countAll() {
        ensureAllLoaded();
        int n = 0;
        for (var m : tasks.values()) n += m.size();
        return n;
    }

    private Path file(String sessionId) {
        if (dir == null || sessionId == null || !sessionId.matches("[A-Za-z0-9._-]{1,64}")) {
            return null;
        }
        return dir.resolve(sessionId + ".json");
    }

    /** 测试辅助：清空内存缓存（模拟重启）。 */
    synchronized void reload() {
        tasks.clear();
        loaded.clear();
        loadFailed.clear();
    }

    /** 测试辅助：当前内存中的任务数（不触发磁盘加载）。 */
    synchronized int cachedCount() {
        int n = 0;
        for (var m : tasks.values()) n += m.size();
        return n;
    }
}
