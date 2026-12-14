package com.jujin.harness.factor.run;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.dsl.DslArtifact;
import com.jujin.harness.factor.dsl.DslStatus;
import com.jujin.harness.factor.dsl.FactorAst;
import com.jujin.harness.factor.dsl.FactorDataProvider;
import com.jujin.harness.factor.dsl.FactorDslChecker;
import com.jujin.harness.factor.dsl.FactorDslEvaluator;
import com.jujin.harness.factor.dsl.FactorDslParser;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.kernel.AtomicWrite;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 默认因子运行服务（E2）：单线程队列 + 状态机 + 按 runId 隔离的截面值。
 *
 * <p>状态内存保存；每日值写 {@code valuesRoot/{runId}/{date}.json}（0600）。
 * {@code values(ref,date)} 只读该 ref 最近一次 COMPLETED run；{@code valuesOf(runId,date)}
 * 按运行隔离。provider 只在队列线程使用（beginRange/求值）。
 */
public final class DefaultFactorRunService implements FactorRunService {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultFactorRunService.class);
    public static final int MAX_CODES = 500;
    public static final int MAX_DATES = 250;

    private static final class Run {
        final String runId;
        final FactorRunRequest request;
        final AtomicBoolean cancelled = new AtomicBoolean();
        volatile FactorRunState state = FactorRunState.QUEUED;
        volatile double progress;
        volatile long rows;
        volatile int dates;
        volatile double coverage;
        volatile String error = "";
        volatile long startedAt;
        volatile long finishedAt;
        volatile Map<String, Map<String, Double>> values = Map.of();

        Run(String runId, FactorRunRequest request) {
            this.runId = runId;
            this.request = request;
        }

        FactorRunStatus snapshot() {
            return new FactorRunStatus(runId, request.factorRef(), state, progress, rows,
                dates, coverage, error, startedAt, finishedAt);
        }
    }

    private final FactorDslRegistry registry;
    private final FactorDataProvider provider;
    private final Path valuesRoot;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    /** ref（含 custom/factor 两种形态）→ 最近一次 COMPLETED run。 */
    private final Map<String, String> latestCompleted = new ConcurrentHashMap<>();
    private static final String COMPLETED_MARKER = ".completed";
    private final ExecutorService queue = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "factor-run-queue");
        t.setDaemon(true);
        return t;
    });

    /** 仅用于契约发现；未配置时 submit 抛 IllegalStateException。 */
    public DefaultFactorRunService() {
        this.registry = null;
        this.provider = null;
        this.valuesRoot = null;
    }

    public DefaultFactorRunService(FactorDslRegistry registry, FactorDataProvider provider,
                                   Path valuesRoot) {
        this.registry = registry;
        this.provider = provider;
        this.valuesRoot = valuesRoot;
    }

    @Override
    public String submit(FactorRunRequest request) {
        if (registry == null || provider == null) {
            throw new IllegalStateException("FactorRunService 未配置（缺少 registry/provider）");
        }
        if (request == null) throw new IllegalArgumentException("request 不能为空");
        var artifact = registry.resolve(request.factorRef());
        if (artifact == null) throw new IllegalArgumentException("因子不存在: " + request.factorRef());
        if (artifact.status() != DslStatus.VALIDATED && artifact.status() != DslStatus.PUBLISHED) {
            throw new IllegalArgumentException("只能运行 VALIDATED/PUBLISHED 因子，当前 "
                + artifact.status().wire());
        }
        if (request.universe() != null && !request.universe().isBlank()
            && !request.universe().equalsIgnoreCase("CN")) {
            throw new IllegalArgumentException("v1 只支持 universe=CN");
        }
        LocalDate start, end;
        try {
            start = LocalDate.parse(request.start());
            end = LocalDate.parse(request.end());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("start/end 需为 YYYY-MM-DD");
        }
        if (end.isBefore(start)) throw new IllegalArgumentException("start 晚于 end");
        if (end.isAfter(com.jujin.harness.market.TimeUtils.nowCn())) {
            throw new IllegalArgumentException("end 不得晚于今天");
        }
        if (!request.codes().isEmpty() && request.codes().size() > MAX_CODES) {
            throw new IllegalArgumentException("codes 最多 " + MAX_CODES + " 个（全市场分批留 E3）");
        }
        FactorAst.ParsedFactor parsed;
        try {
            parsed = FactorDslParser.parse(artifact.source());
        } catch (FactorAst.DslException e) {
            throw new IllegalArgumentException("因子源码解析失败: " + e.getMessage());
        }
        var check = FactorDslChecker.check(parsed);
        if (!check.ok()) {
            throw new IllegalArgumentException("因子静态校验失败: "
                + check.errors().get(0).message());
        }
        convertParams(parsed, check.windowParams(), request.params());
        String runId = "fr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        var run = new Run(runId, request);
        runs.put(runId, run);
        queue.submit(() -> execute(run, artifact));
        return runId;
    }

    @Override
    public FactorRunStatus status(String runId) {
        var run = runId == null ? null : runs.get(runId);
        return run == null ? null : run.snapshot();
    }

    @Override
    public boolean cancel(String runId) {
        var run = runId == null ? null : runs.get(runId);
        if (run == null) return false;
        synchronized (run) {
            if (run.state != FactorRunState.QUEUED && run.state != FactorRunState.RUNNING) {
                return false;
            }
            run.cancelled.set(true);
            run.state = FactorRunState.CANCELLED;
            run.progress = 1.0;
            run.finishedAt = System.currentTimeMillis();
            deleteRunDir(run.runId);
            return true;
        }
    }

    @Override
    public Map<String, Double> values(String factorRef, String date) {
        if (factorRef == null || date == null) return Map.of();
        String latestRun = latestCompleted.get(factorRef);
        if (latestRun == null) {
            var art = registry == null ? null : registry.resolve(factorRef);
            if (art != null) {
                latestRun = latestCompleted.get("custom:" + art.id() + "@" + art.version());
                if (latestRun == null) latestRun = readLatestPointer(art.ref());
            }
            if (latestRun == null) latestRun = readLatestPointer(factorRef);
        }
        return latestRun == null ? Map.of() : valuesOf(latestRun, date);
    }

    @Override
    public Map<String, Double> valuesOf(String runId, String date) {
        if (runId == null || date == null) return Map.of();
        var run = runs.get(runId);
        if (run != null) {
            // 本进程内：只有 COMPLETED 可读；RUNNING/QUEUED/FAILED/CANCELLED 一律空。
            if (run.state != FactorRunState.COMPLETED) return Map.of();
            var v = run.values.get(date);
            return v == null ? Map.of() : Map.copyOf(v);
        }
        // 重启恢复：run 不在内存时按 .completed marker 读文件。
        return readValuesFile(runId, date);
    }

    private void execute(Run run, DslArtifact artifact) {
        synchronized (run) {
            if (run.cancelled.get() || run.state != FactorRunState.QUEUED) return;
            run.state = FactorRunState.RUNNING;
            run.startedAt = System.currentTimeMillis();
        }
        try {
            var parsed = FactorDslParser.parse(artifact.source());
            var check = FactorDslChecker.check(parsed);
            var params = convertParams(parsed, check.windowParams(), run.request.params());
            provider.beginRange(run.request.start(), run.request.end());
            List<String> codes = run.request.codes().isEmpty()
                ? provider.universeCodes(MAX_CODES)
                : run.request.codes().stream().distinct().toList();
            if (codes.size() > MAX_CODES) {
                throw new IllegalArgumentException("codes 超过 " + MAX_CODES);
            }
            if (codes.isEmpty()) throw new IllegalStateException("没有可运行标的");
            var dates = provider.tradingDates(run.request.start(), run.request.end());
            if (dates.size() > MAX_DATES) {
                throw new IllegalArgumentException("区间超过 " + MAX_DATES + " 个交易日");
            }
            if (dates.isEmpty()) throw new IllegalStateException("样本区间没有交易日");
            var evaluator = new FactorDslEvaluator(provider);
            var values = evaluator.evaluate(parsed, params, codes, dates);
            if (run.cancelled.get()) return;
            long nonNull = values.values().stream().mapToInt(Map::size).sum();
            var immutable = new LinkedHashMap<String, Map<String, Double>>();
            for (var e : values.entrySet()) immutable.put(e.getKey(), Map.copyOf(e.getValue()));
            storeValues(run, immutable);
            run.rows = nonNull;
            run.dates = dates.size();
            run.coverage = (double) nonNull / Math.max(1, dates.size() * codes.size());
            run.progress = 1.0;
            synchronized (run) {
                if (run.cancelled.get() || run.state != FactorRunState.RUNNING) {
                    deleteRunDir(run.runId);
                    return;
                }
                // 持久化 latest 指针成功后才发布内存/完成；失败由外层 catch 标 FAILED 并清理。
                persistLatestPointers(run, artifact);
                run.values = immutable;
                publishLatest(artifact, run);
                run.state = FactorRunState.COMPLETED;
                run.finishedAt = System.currentTimeMillis();
            }
        } catch (Throwable e) {
            synchronized (run) {
                if (run.state == FactorRunState.RUNNING) {
                    run.state = FactorRunState.FAILED;
                    run.error = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
                    run.progress = 1.0;
                    run.finishedAt = System.currentTimeMillis();
                }
            }
            // 失败/取消都不得留下可读 values（含 marker）
            deleteRunDir(run.runId);
            LOG.warn("[factor-run] {} 失败: {}", run.runId, run.error);
        }
    }

    private void publishLatest(DslArtifact artifact, Run run) {
        latestCompleted.put("custom:" + artifact.id() + "@" + artifact.version(), run.runId);
        latestCompleted.put(artifact.ref(), run.runId);
        latestCompleted.put(run.request.factorRef(), run.runId);
    }

    /** 参数按声明类型/范围/窗口实际值校验；非法抛 IllegalArgumentException。 */
    private static Map<String, Double> convertParams(FactorAst.ParsedFactor f,
                                                     List<String> windowParams,
                                                     Map<String, Object> overrides) {
        var declared = new HashSet<String>();
        for (var p : f.params()) declared.add(p.name());
        if (overrides != null) {
            for (var k : overrides.keySet()) {
                if (!declared.contains(k)) {
                    throw new IllegalArgumentException("未知参数: " + k);
                }
            }
        }
        var out = new LinkedHashMap<String, Double>();
        for (var p : f.params()) {
            Object raw = overrides != null && overrides.containsKey(p.name())
                ? overrides.get(p.name()) : p.defaultValue();
            Double v;
            if (p.type().equals("bool")) {
                if (raw instanceof Boolean b) v = b ? 1.0 : 0.0;
                else if (raw instanceof Number n) v = n.doubleValue() == 0 ? 0.0 : 1.0;
                else if (raw == null) v = 0.0;
                else throw new IllegalArgumentException("参数类型不兼容: " + p.name());
            } else {
                if (raw instanceof Number n) v = n.doubleValue();
                else if (raw == null) throw new IllegalArgumentException("缺少参数: " + p.name());
                else throw new IllegalArgumentException("参数类型不兼容: " + p.name());
            }
            if (p.hasRange() && (v < p.min() || v > p.max())) {
                throw new IllegalArgumentException("参数 $" + p.name() + " 超出范围");
            }
            if (p.type().equals("int") && v != Math.rint(v)) {
                throw new IllegalArgumentException("参数 $" + p.name() + " 必须是整数");
            }
            if (windowParams.contains(p.name()) && (v < 1 || v > 250)) {
                throw new IllegalArgumentException("窗口参数 $" + p.name() + " 需在 1..250");
            }
            out.put(p.name(), v);
        }
        return out;
    }

    /** 先写全部文件，任一失败抛 IOException；全部成功后才由调用方发布内存/最新指针。 */
    private void storeValues(Run run, Map<String, Map<String, Double>> values)
            throws IOException {
        if (valuesRoot == null) return;   // 测试/嵌入：仅内存
        Path dir = valuesRoot.resolve(run.runId);
        Files.createDirectories(dir);
        try {
            for (var e : values.entrySet()) {
                if (run.cancelled.get()) throw new IOException("cancelled");
                AtomicWrite.writePrivate(dir.resolve(e.getKey() + ".json"),
                    JsonUtils.toJson(e.getValue()) + "\n");
            }
            if (run.cancelled.get()) throw new IOException("cancelled");
            AtomicWrite.writePrivate(dir.resolve(COMPLETED_MARKER), "ok\n");
            if (run.cancelled.get()) throw new IOException("cancelled");
        } catch (IOException e) {
            try (var files = Files.list(dir)) {
                files.forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
            } catch (IOException ignored) { }
            throw e;
        }
    }

    /** 持久化 latest 指针：values/latest/{sha256(ref)}.json（0600 原子写）。 */
    private void persistLatestPointers(Run run, DslArtifact artifact) throws IOException {
        if (valuesRoot == null) return;
        Path dir = valuesRoot.resolve("latest");
        Files.createDirectories(dir);
        for (String ref : List.of(run.request.factorRef(),
                "custom:" + artifact.id() + "@" + artifact.version(), artifact.ref())) {
            AtomicWrite.writePrivate(dir.resolve(hashRef(ref) + ".json"),
                JsonUtils.toJson(Map.of("runId", run.runId, "ref", ref)) + "\n");
        }
    }

    private String readLatestPointer(String ref) {
        if (valuesRoot == null || ref == null) return null;
        try {
            Path file = valuesRoot.resolve("latest").resolve(hashRef(ref) + ".json");
            if (!Files.isRegularFile(file)) return null;
            var o = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            String runId = o.getString("runId");
            return runId == null || runId.isBlank() ? null : runId;
        } catch (RuntimeException | IOException e) {
            return null;
        }
    }

    private void deleteRunDir(String runId) {
        if (valuesRoot == null || runId == null || !runId.matches("[A-Za-z0-9_-]{1,64}")) return;
        Path dir = valuesRoot.resolve(runId);
        try {
            if (!Files.isDirectory(dir)) return;
            try (var files = Files.list(dir)) {
                files.forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
            }
            Files.deleteIfExists(dir);
        } catch (IOException ignored) { }
    }

    static String hashRef(String ref) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(ref.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(ref.hashCode());
        }
    }

    private Map<String, Double> readValuesFile(String runId, String date) {
        if (valuesRoot == null || !date.matches("\\d{4}-\\d{2}-\\d{2}")) return Map.of();
        if (!runId.matches("[A-Za-z0-9_-]{1,64}")) return Map.of();
        try {
            Path dir = valuesRoot.resolve(runId);
            if (!Files.isRegularFile(dir.resolve(COMPLETED_MARKER))) return Map.of();
            Path file = dir.resolve(date + ".json");
            if (!Files.isRegularFile(file)) return Map.of();
            JsonObject o = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            var out = new LinkedHashMap<String, Double>();
            for (String k : o.keySet()) {
                Object v = o.get(k);
                if (v instanceof Number n) out.put(k, n.doubleValue());
            }
            return Map.copyOf(out);
        } catch (RuntimeException | IOException e) {
            return Map.of();
        }
    }
}
