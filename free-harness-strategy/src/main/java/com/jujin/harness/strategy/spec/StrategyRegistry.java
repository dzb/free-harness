package com.jujin.harness.strategy.spec;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.dsl.DslStatus;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.score.CustomProfilePin;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * StrategySpec 注册表（E6/E8）：版本化存储 strategies/{id}/v{version}.json（0600 原子写）；
 * 兼容旧 strategies/{id}.json（视为 v1/PUBLISHED）；生命周期 DRAFT→PUBLISHED→DEPRECATED/
 * RETIRED，单 id 仅一个 PUBLISHED；usage 仅反映当前 PUBLISHED 的 custom refs；
 * GC/审计/tombstone。
 */
public final class StrategyRegistry {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(StrategyRegistry.class);

    public record Result(boolean ok, StrategySpec spec, String code, String message) {
        public static Result ok(StrategySpec s) { return new Result(true, s, null, null); }
        public static Result error(String code, String message) {
            return new Result(false, null, code, message);
        }
    }

    /** strategyParams 白名单（回测可运行参数；受控键 strategy/profileId/profileFingerprint/params/strategySpecId 除外）。 */
    public static final Set<String> STRATEGY_PARAM_KEYS = Set.of(
        "start", "end", "capital", "warmupDays", "maxDrawdown",
        "trailingStop", "reentryConfirmDays", "bearExitConfirmDays",
        "heldDailyScoring", "weeklyTrendConfirm",
        "baseLots", "addProfit", "addInterval", "addMax", "firstAddPct",
        "stopLoss", "trailing", "trailingExit", "fullExitBelow", "wideStop");

    private final Path root;
    private final com.jujin.harness.backtest.plugin.StrategyPluginRegistry plugins;
    private final CustomScoringProfileStore profiles;
    private final FactorDslRegistry dslRegistry;
    private final Object lock = new Object();
    private static final java.util.concurrent.ConcurrentHashMap<String,
        java.util.concurrent.locks.ReentrantLock> JVM_ID_LOCKS =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** 跨实例/跨进程按 id 串行化发布/退役等读改写；JVM 内先串行避免 FileLock 重叠异常。 */
    private Result withIdFileLock(String id, java.util.function.Supplier<Result> action) {
        String key = root.toAbsolutePath().normalize() + "|" + id;
        var jl = JVM_ID_LOCKS.computeIfAbsent(key,
            k -> new java.util.concurrent.locks.ReentrantLock());
        jl.lock();
        try {
            Path lockDir = root.resolve(".locks");
            Files.createDirectories(lockDir);
            Path lockFile = lockDir.resolve(id + ".lock");
            try (var ch = java.nio.channels.FileChannel.open(lockFile,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE);
                 var ignored = ch.lock()) {
                return action.get();
            }
        } catch (IOException e) {
            return Result.error("STORE_ERROR", "策略锁获取失败: " + e.getMessage());
        } finally {
            jl.unlock();
        }
    }

    public StrategyRegistry() {
        this(DataLayout.strategiesDir(), null, null, null);
    }

    public StrategyRegistry(Path root,
                            com.jujin.harness.backtest.plugin.StrategyPluginRegistry plugins,
                            CustomScoringProfileStore profiles,
                            FactorDslRegistry dslRegistry) {
        this.root = root;
        this.plugins = plugins;
        this.profiles = profiles;
        this.dslRegistry = dslRegistry;
    }

    // ── 存储路径 ─────────────────────────────────────────

    private Path versionDir(String id) { return root.resolve(id); }

    private Path versionFile(String id, int version) {
        return versionDir(id).resolve("v" + version + ".json");
    }

    private Path legacyFile(String id) { return root.resolve(id + ".json"); }

    /** 审计文件：strategies 同级 audit/strategies.jsonl（root 无 parent 时 root/audit/...）。 */
    public Path auditFile() {
        Path parent = root.toAbsolutePath().getParent();
        return (parent == null ? root : parent).resolve("audit").resolve("strategies.jsonl");
    }

    // ── 读取 ─────────────────────────────────────────────

    public StrategySpec get(String id) {
        var all = versions(id);
        return all.isEmpty() ? null : all.get(all.size() - 1);
    }

    public StrategySpec get(String id, int version) {
        if (id == null || !id.matches("[a-z][a-z0-9_-]{1,63}") || version < 1) return null;
        Path f = versionFile(id, version);
        if (Files.isRegularFile(f)) {
            var s = readSpec(f);
            if (s != null && id.equals(s.id()) && s.version() == version) return s;
        }
        if (version == 1) {
            Path legacy = legacyFile(id);
            if (Files.isRegularFile(legacy)) {
                var s = readSpec(legacy);
                if (s != null && id.equals(s.id())) {
                    // 旧文件缺 version/status 时 fromMap 已默认 v1/PUBLISHED
                    return s.version() == 1 ? s : s.withVersion(1);
                }
            }
        }
        return null;
    }

    private StrategySpec readSpec(Path file) {
        try {
            var o = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (o == null) return null;
            var spec = StrategySpec.fromMap(o.toMap());
            if (spec == null) return null;
            StrategySpec.validateShape(spec);
            return spec;
        } catch (Exception e) {
            return null;
        }
    }

    /** 该 id 全部版本（按 version 升序；新目录优先于旧单文件）。 */
    public List<StrategySpec> versions(String id) {
        if (id == null || !id.matches("[a-z][a-z0-9_-]{1,63}")) return List.of();
        var byVersion = new TreeMap<Integer, StrategySpec>();
        Path dir = versionDir(id);
        if (Files.isDirectory(dir)) {
            try (var files = Files.list(dir)) {
                for (Path f : files.toList()) {
                    String n = f.getFileName().toString();
                    if (!n.matches("v\\d+\\.json")) continue;
                    var s = readSpec(f);
                    if (s == null || !id.equals(s.id())) continue;
                    int fileVersion;
                    try { fileVersion = Integer.parseInt(n.substring(1, n.length() - 5)); }
                    catch (NumberFormatException ex) { continue; }
                    if (fileVersion != s.version()) continue;
                    byVersion.put(s.version(), s);
                }
            } catch (IOException ignored) { }
        }
        if (!byVersion.containsKey(1)) {
            Path legacy = legacyFile(id);
            if (Files.isRegularFile(legacy)) {
                var s = readSpec(legacy);
                if (s != null && id.equals(s.id()) && s.version() == 1) byVersion.put(1, s);
            }
        }
        return List.copyOf(byVersion.values());
    }

    /** 所有 id 所有版本（按 id、version 升序）。 */
    public List<StrategySpec> list() {
        var ids = new java.util.TreeSet<String>();
        if (Files.isDirectory(root)) {
            try (var entries = Files.list(root)) {
                for (Path p : entries.toList()) {
                    String n = p.getFileName().toString();
                    if (Files.isDirectory(p)) {
                        if (n.matches("[a-z][a-z0-9_-]{1,63}")) ids.add(n);
                    } else if (n.endsWith(".json")) {
                        String id = n.substring(0, n.length() - 5);
                        if (id.matches("[a-z][a-z0-9_-]{1,63}")) ids.add(id);
                    }
                }
            } catch (IOException ignored) { }
        }
        var out = new ArrayList<StrategySpec>();
        for (String id : ids) out.addAll(versions(id));
        return out;
    }

    // ── 校验 ─────────────────────────────────────────────

    private Result validateSemantic(StrategySpec input, int version, DslStatus status,
                                    long createdAt, long updatedAt) {
        try {
            StrategySpec.validateShape(input);
        } catch (IllegalArgumentException e) {
            return Result.error("INVALID_ARGUMENT", e.getMessage());
        }
        if (plugins == null) {
            return Result.error("INVALID_ARGUMENT", "策略插件注册表未配置");
        }
        List<String> pluginIds;
        try {
            pluginIds = plugins.all().stream()
                .map(com.jujin.harness.backtest.plugin.StrategyPlugin::id).toList();
        } catch (RuntimeException e) {
            return Result.error("INVALID_ARGUMENT", "策略插件不可用: " + e.getMessage());
        }
        if (!pluginIds.contains(input.baseStrategy())) {
            return Result.error("INVALID_ARGUMENT", "未知 baseStrategy: " + input.baseStrategy());
        }
        String profileId = input.profileId();
        String normalizedFp = null;
        if (profileId == null) {
            if (input.params() != null && !input.params().isEmpty()) {
                return Result.error("INVALID_ARGUMENT", "无 profileId 时 params 必须为空");
            }
            if (input.profileFingerprint() != null) {
                return Result.error("INVALID_ARGUMENT", "无 profileId 时 profileFingerprint 必须为 null");
            }
        } else {
            if (profiles == null) {
                return Result.error("INVALID_ARGUMENT", "画像存储未配置");
            }
            var profile = profiles.get(profileId);
            if (profile == null) {
                return Result.error("INVALID_ARGUMENT", "画像不存在: " + profileId);
            }
            if (dslRegistry == null) {
                return Result.error("INVALID_ARGUMENT", "因子注册表未配置");
            }
            CustomProfilePin pin;
            try {
                pin = CustomProfilePin.of(profile, dslRegistry, input.params());
            } catch (IllegalArgumentException e) {
                return Result.error("INVALID_ARGUMENT", e.getMessage());
            }
            String actual = pin.fingerprint();
            if (input.profileFingerprint() != null && !input.profileFingerprint().equals(actual)) {
                return Result.error("INVALID_ARGUMENT", "画像指纹不匹配: 期望 "
                    + input.profileFingerprint() + "，当前 " + actual);
            }
            normalizedFp = actual;
        }
        var normalized = new StrategySpec(input.id(), input.name(), input.description(),
            input.baseStrategy(), profileId, normalizedFp, input.params(),
            input.strategyParams(), input.tags(), createdAt, updatedAt, version, status);
        return Result.ok(normalized);
    }

    // ── 写操作 ───────────────────────────────────────────

    /** create：v1 DRAFT；重复 id（任何版本）→ CONFLICT；不登记 active usage。 */
    public Result create(StrategySpec input) {
        synchronized (lock) {
            if (input == null) return Result.error("INVALID_ARGUMENT", "spec 不能为空");
            long now = System.currentTimeMillis();
            var checked = validateSemantic(input, 1, DslStatus.DRAFT, now, now);
            if (!checked.ok()) return checked;
            var spec = checked.spec();
            if (!versions(spec.id()).isEmpty() || Files.exists(legacyFile(spec.id()))) {
                return Result.error("CONFLICT", "策略 id 已存在: " + spec.id());
            }
            Path file = versionFile(spec.id(), 1);
            try {
                Files.createDirectories(versionDir(spec.id()));
                try {
                    Files.createFile(file);
                } catch (java.nio.file.FileAlreadyExistsException duplicate) {
                    return Result.error("CONFLICT", "策略 id 已存在: " + spec.id());
                }
                AtomicWrite.writePrivate(file, JsonUtils.toPrettyJson(spec.toJson()) + "\n");
            } catch (IOException e) {
                try { Files.deleteIfExists(file); } catch (IOException ignored) { }
                return Result.error("STORE_ERROR", "策略写入失败: " + e.getMessage());
            }
            audit("created", spec, null, DslStatus.DRAFT.wire(), "admin");
            return Result.ok(spec);
        }
    }

    /** update：最新是 DRAFT 原地改该版本；否则新建下一版本 DRAFT。 */
    public Result update(String id, StrategySpec input) {
        synchronized (lock) {
            if (input == null) return Result.error("INVALID_ARGUMENT", "spec 不能为空");
            if (!id.equals(input.id())) {
                return Result.error("INVALID_ARGUMENT", "body id 与路径不一致: "
                    + input.id() + " vs " + id);
            }
            var latest = get(id);
            if (latest == null) return Result.error("NOT_FOUND", "策略不存在: " + id);
            long now = System.currentTimeMillis();
            boolean inPlace = latest.status() == DslStatus.DRAFT;
            if (inPlace) {
                var checked = validateSemantic(input, latest.version(), DslStatus.DRAFT,
                    latest.createdAt(), now);
                if (!checked.ok()) return checked;
                var spec = checked.spec();
                try {
                    Files.createDirectories(versionDir(id));
                    AtomicWrite.writePrivate(versionFile(id, spec.version()),
                        JsonUtils.toPrettyJson(spec.toJson()) + "\n");
                } catch (IOException e) {
                    return Result.error("STORE_ERROR", "策略写入失败: " + e.getMessage());
                }
                audit("updated", spec, DslStatus.DRAFT.wire(), DslStatus.DRAFT.wire(), "admin");
                return Result.ok(spec);
            }
            // 新 DRAFT 版本：原子 createFile 占位分配版本号，避免跨实例覆盖。
            var lastErr = Result.<StrategySpec>error("STORE_ERROR", "策略版本分配失败");
            for (int attempt = 0; attempt < 100; attempt++) {
                int version = latest.version() + 1 + attempt;
                var checked = validateSemantic(input, version, DslStatus.DRAFT, now, now);
                if (!checked.ok()) return checked;
                var spec = checked.spec();
                Path file = versionFile(id, version);
                try {
                    Files.createDirectories(versionDir(id));
                    try {
                        Files.createFile(file);
                    } catch (java.nio.file.FileAlreadyExistsException taken) {
                        continue;
                    }
                    AtomicWrite.writePrivate(file, JsonUtils.toPrettyJson(spec.toJson()) + "\n");
                } catch (IOException e) {
                    try { Files.deleteIfExists(file); } catch (IOException ignored) { }
                    return Result.error("STORE_ERROR", "策略写入失败: " + e.getMessage());
                }
                audit("version_created", spec, latest.status().wire(),
                    DslStatus.DRAFT.wire(), "admin");
                return Result.ok(spec);
            }
            return lastErr;
        }
    }

    /** 显式新建下一 DRAFT 版本（body 字段解析后的 spec，id 必须匹配）。 */
    public Result createVersion(String id, StrategySpec input) {
        synchronized (lock) {
            if (input == null) return Result.error("INVALID_ARGUMENT", "spec 不能为空");
            if (!id.equals(input.id())) {
                return Result.error("INVALID_ARGUMENT", "body id 与路径不一致: "
                    + input.id() + " vs " + id);
            }
            var latest = get(id);
            if (latest == null) return Result.error("NOT_FOUND", "策略不存在: " + id);
            long now = System.currentTimeMillis();
            for (int attempt = 0; attempt < 100; attempt++) {
                int version = latest.version() + 1 + attempt;
                var checked = validateSemantic(input, version, DslStatus.DRAFT, now, now);
                if (!checked.ok()) return checked;
                var spec = checked.spec();
                Path file = versionFile(id, version);
                try {
                    Files.createDirectories(versionDir(id));
                    try {
                        Files.createFile(file);
                    } catch (java.nio.file.FileAlreadyExistsException taken) {
                        continue;
                    }
                    AtomicWrite.writePrivate(file, JsonUtils.toPrettyJson(spec.toJson()) + "\n");
                } catch (IOException e) {
                    try { Files.deleteIfExists(file); } catch (IOException ignored) { }
                    return Result.error("STORE_ERROR", "策略写入失败: " + e.getMessage());
                }
                audit("version_created", spec, latest.status().wire(), DslStatus.DRAFT.wire(),
                    "admin");
                return Result.ok(spec);
            }
            return Result.error("STORE_ERROR", "策略版本分配失败");
        }
    }

    /** publish：仅 DRAFT→PUBLISHED；同 id 其它 PUBLISHED 自动 DEPRECATED；同步 active usage。 */
    public Result publish(String id, int version) {
        synchronized (lock) {
            return withIdFileLock(id, () -> publishLocked(id, version));
        }
    }

    private Result publishLocked(String id, int version) {
        synchronized (lock) {
            var target = get(id, version);
            if (target == null) return Result.error("NOT_FOUND", "策略不存在: " + id + "@" + version);
            if (target.status() != DslStatus.DRAFT) {
                return Result.error("INVALID_ARGUMENT", "仅 DRAFT 可 publish: "
                    + target.status().wire());
            }
            long now = System.currentTimeMillis();
            var recheck = validateSemantic(target, target.version(), DslStatus.DRAFT,
                target.createdAt(), now);
            if (!recheck.ok()) return recheck;
            target = recheck.spec();
            var toWrite = new ArrayList<StrategySpec>();
            for (var s : versions(id)) {
                if (s.version() != version && s.status() == DslStatus.PUBLISHED) {
                    toWrite.add(s.withStatus(DslStatus.DEPRECATED, now));
                }
            }
            var published = target.withStatus(DslStatus.PUBLISHED, now);
            toWrite.add(published);
            if (!writeAllAndSync(id, toWrite)) {
                return Result.error("STORE_ERROR", "策略状态写入或引用登记失败，已回滚");
            }
            audit("published", published, DslStatus.DRAFT.wire(), DslStatus.PUBLISHED.wire(),
                "admin");
            for (var s : toWrite) {
                if (s.status() == DslStatus.DEPRECATED && s.version() != version) {
                    var old = get(id, s.version());
                    audit("deprecated", old == null ? s : old,
                        DslStatus.PUBLISHED.wire(), DslStatus.DEPRECATED.wire(),
                        "superseded by v" + version);
                }
            }
            return Result.ok(published);
        }
    }

    /** retire：PUBLISHED/DEPRECATED → RETIRED；退役当前 PUBLISHED 清 active usage。 */
    public Result retire(String id, int version) {
        synchronized (lock) {
            return withIdFileLock(id, () -> retireLocked(id, version));
        }
    }

    private Result retireLocked(String id, int version) {
        synchronized (lock) {
            var target = get(id, version);
            if (target == null) return Result.error("NOT_FOUND", "策略不存在: " + id + "@" + version);
            if (target.status() != DslStatus.PUBLISHED
                && target.status() != DslStatus.DEPRECATED) {
                return Result.error("INVALID_ARGUMENT", "仅 PUBLISHED/DEPRECATED 可 retire: "
                    + target.status().wire());
            }
            long now = System.currentTimeMillis();
            var retired = target.withStatus(DslStatus.RETIRED, now);
            if (!writeAllAndSync(id, List.of(retired))) {
                return Result.error("STORE_ERROR", "策略状态写入或引用清理失败，已回滚");
            }
            audit("retired", retired, target.status().wire(), DslStatus.RETIRED.wire(), "admin");
            return Result.ok(retired);
        }
    }

    /** delete：仅删最新 DRAFT（无 draft/最新非 draft → INVALID_ARGUMENT）。 */
    public Result delete(String id) {
        synchronized (lock) {
            var latest = get(id);
            if (latest == null) return Result.error("NOT_FOUND", "策略不存在: " + id);
            if (latest.status() != DslStatus.DRAFT) {
                return Result.error("INVALID_ARGUMENT", "仅可删除最新 DRAFT 版本: "
                    + latest.status().wire());
            }
            return deleteVersionLocked(latest);
        }
    }

    /** delete(id, version)：仅删除指定 DRAFT 版本。 */
    public Result delete(String id, int version) {
        synchronized (lock) {
            var target = get(id, version);
            if (target == null) return Result.error("NOT_FOUND", "策略不存在: " + id + "@" + version);
            if (target.status() != DslStatus.DRAFT) {
                return Result.error("INVALID_ARGUMENT", "仅可删除 DRAFT 版本: "
                    + target.status().wire());
            }
            return deleteVersionLocked(target);
        }
    }

    private Result deleteVersionLocked(StrategySpec target) {
        String id = target.id();
        int version = target.version();
        Path newF = versionFile(id, version);
        Path legacyF = version == 1 ? legacyFile(id) : null;
        String oldNew = null, oldLegacy = null;
        try {
            if (Files.isRegularFile(newF)) oldNew = Files.readString(newF, StandardCharsets.UTF_8);
            if (legacyF != null && Files.isRegularFile(legacyF)) {
                oldLegacy = Files.readString(legacyF, StandardCharsets.UTF_8);
            }
            Files.deleteIfExists(newF);
            if (legacyF != null) Files.deleteIfExists(legacyF);
        } catch (IOException e) {
            return Result.error("STORE_ERROR", "策略删除失败: " + e.getMessage());
        }
        try {
            syncUsageForId(id);
        } catch (RuntimeException e) {
            restoreFile(newF, oldNew);
            if (legacyF != null) restoreFile(legacyF, oldLegacy);
            return Result.error("STORE_ERROR", "策略引用同步失败，已回滚: " + e.getMessage());
        }
        cleanupEmptyDir(id);
        audit("deleted", target, DslStatus.DRAFT.wire(), "deleted", "admin");
        return Result.ok(target);
    }

    /** 原子写一批版本并同步 active usage；任一失败按快照恢复全部文件。 */
    private boolean writeAllAndSync(String id, List<StrategySpec> specs) {
        var snapshots = new LinkedHashMap<Path, String>();
        var written = new ArrayList<Path>();
        try {
            for (var s : specs) {
                Path f = versionFile(id, s.version());
                if (!snapshots.containsKey(f)) {
                    snapshots.put(f, Files.isRegularFile(f)
                        ? Files.readString(f, StandardCharsets.UTF_8) : null);
                }
                Files.createDirectories(f.getParent());
                AtomicWrite.writePrivate(f, JsonUtils.toPrettyJson(s.toJson()) + "\n");
                written.add(f);
            }
        } catch (IOException e) {
            restoreSnapshots(snapshots);
            LOG.warn("策略发布/退役写入失败（{}）: {}", id, e.getMessage());
            return false;
        }
        try {
            syncUsageForId(id);
        } catch (RuntimeException e) {
            restoreSnapshots(snapshots);
            LOG.warn("策略 usage 同步失败（{}）: {}", id, e.getMessage());
            return false;
        }
        return true;
    }

    private void restoreSnapshots(Map<Path, String> snapshots) {
        for (var e : snapshots.entrySet()) restoreFile(e.getKey(), e.getValue());
    }

    private static void restoreFile(Path file, String content) {
        try {
            if (content == null) Files.deleteIfExists(file);
            else AtomicWrite.writePrivate(file, content);
        } catch (IOException e) {
            LOG.warn("策略文件恢复失败（{}）: {}", file, e.getMessage());
        }
    }

    private void cleanupEmptyDir(String id) {
        try {
            Path dir = versionDir(id);
            if (!Files.isDirectory(dir)) return;
            try (var fs = Files.list(dir)) {
                if (fs.findAny().isEmpty()) Files.deleteIfExists(dir);
            }
        } catch (IOException ignored) { }
    }

    /** active usage 仅反映该 id 当前 PUBLISHED 版本（无 published 则清空 active）。 */
    private void syncUsageForId(String id) {
        if (dslRegistry == null) return;
        var refs = new ArrayList<String>();
        StrategySpec published = null;
        for (var s : versions(id)) {
            if (s.status() == DslStatus.PUBLISHED && (published == null
                    || s.version() > published.version())) published = s;
        }
        if (published != null && published.profileId() != null && profiles != null) {
            var profile = profiles.get(published.profileId());
            if (profile != null && profile.weights() != null) {
                for (String k : profile.weights().keySet()) {
                    if (k != null && k.startsWith("custom:")) refs.add(k);
                }
            }
        }
        java.util.Collections.sort(refs);
        dslRegistry.recordUsage("strategy", "strategy:" + id, refs, true);
    }

    // ── 回测解析 ─────────────────────────────────────────

    /** 解析 specRef：id（默认最新 PUBLISHED）或 id@N（必须 PUBLISHED）。 */
    private StrategySpec resolvePublished(String specRef) {
        if (specRef == null || specRef.isBlank()) {
            throw new IllegalArgumentException("strategySpecId 不能为空");
        }
        String raw = specRef.strip();
        if (raw.startsWith("strategy:")) raw = raw.substring("strategy:".length());
        String id = raw;
        Integer version = null;
        int at = raw.lastIndexOf('@');
        if (at > 0) {
            id = raw.substring(0, at);
            String vs = raw.substring(at + 1);
            if (!vs.matches("[0-9]+")) {
                throw new IllegalArgumentException("策略版本非法: " + specRef);
            }
            try {
                version = Integer.parseInt(vs);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("策略版本非法: " + specRef);
            }
            if (version < 1) throw new IllegalArgumentException("策略版本非法: " + specRef);
        }
        if (version != null) {
            var spec = get(id, version);
            if (spec == null) throw new IllegalArgumentException("策略不存在: " + specRef);
            if (spec.status() != DslStatus.PUBLISHED) {
                throw new IllegalArgumentException("策略版本非 PUBLISHED: " + specRef
                    + "（当前 " + spec.status().wire() + "）");
            }
            return spec;
        }
        StrategySpec best = null;
        for (var s : versions(id)) {
            if (s.status() == DslStatus.PUBLISHED
                && (best == null || s.version() > best.version())) best = s;
        }
        if (best == null) {
            throw new IllegalArgumentException("策略不存在或无 PUBLISHED 版本: " + specRef);
        }
        return best;
    }

    /**
     * 解析回测入参：strategy=baseStrategy；有画像时带 profileId/profileFingerprint/params（副本）；
     * spec.strategyParams 先摊平再叠加 overrides；strategy/profileId/profileFingerprint/params
     * 禁止覆盖（IAE）；未知/无 PUBLISHED/非 PUBLISHED IAE。
     */
    public Map<String, Object> resolveBacktestParams(String specRef, Map<String, Object> overrides) {
        var spec = resolvePublished(specRef);
        if (overrides != null) {
            for (String forbidden : List.of("strategy", "profileId", "profileFingerprint", "params")) {
                if (overrides.containsKey(forbidden)) {
                    throw new IllegalArgumentException("策略覆盖参数冲突: " + forbidden
                        + " 由 StrategySpec 管理，不允许覆盖");
                }
            }
        }
        var out = new LinkedHashMap<String, Object>();
        out.putAll(spec.strategyParams());
        if (overrides != null) {
            for (var e : overrides.entrySet()) {
                if ("strategySpecId".equals(e.getKey())) continue;
                out.put(e.getKey(), e.getValue());
            }
        }
        out.put("strategy", spec.baseStrategy());
        if (spec.profileId() != null) {
            out.put("profileId", spec.profileId());
            out.put("profileFingerprint", spec.profileFingerprint());
            out.put("params", deepMutableCopy(spec.params()));
        }
        return out;
    }

    private static Object deepMutableCopy(Object v) {
        if (v instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<String, Object>();
            for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()), deepMutableCopy(e.getValue()));
            return out;
        }
        if (v instanceof Iterable<?> it) {
            var list = new ArrayList<Object>();
            for (Object o : it) list.add(deepMutableCopy(o));
            return list;
        }
        return v;
    }

    // ── GC / 审计 ────────────────────────────────────────

    private static long daysProp(String name, long def) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) return def;
        try {
            long v = Long.parseLong(raw.strip());
            return v < 0 ? def : v;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public Map<String, Object> gcPreview() { return gcPreview(System.currentTimeMillis()); }

    public Map<String, Object> gcPreview(long nowMillis) {
        long draftDays = daysProp("strategy.gc.draftDays", 30);
        long retiredDays = daysProp("strategy.gc.retiredDays", 365);
        synchronized (lock) {
            var candidates = new ArrayList<Map<String, Object>>();
            long cDelete = 0, cPurge = 0;
            var specs = new ArrayList<>(list());
            specs.sort(Comparator.comparing(StrategySpec::id).thenComparingInt(StrategySpec::version));
            for (var s : specs) {
                long keepDays;
                String action;
                if (s.status() == DslStatus.DRAFT) {
                    keepDays = draftDays; action = "delete";
                } else if (s.status() == DslStatus.RETIRED) {
                    keepDays = retiredDays; action = "purge";
                } else {
                    continue;
                }
                long ageMs = Math.max(0L, nowMillis - s.updatedAt());
                long ageDays = ageMs / 86_400_000L;
                if (ageDays < keepDays) continue;
                var c = new LinkedHashMap<String, Object>();
                c.put("id", s.id());
                c.put("version", s.version());
                c.put("ref", s.id() + "@" + s.version());
                c.put("status", s.status().wire());
                c.put("action", action);
                c.put("ageDays", ageDays);
                c.put("reason", s.status().wire() + " 超过保留期 " + keepDays + " 天");
                candidates.add(c);
                if ("delete".equals(action)) cDelete++; else cPurge++;
            }
            var counts = new LinkedHashMap<String, Object>();
            counts.put("delete", cDelete);
            counts.put("purge", cPurge);
            var out = new LinkedHashMap<String, Object>();
            out.put("generatedAt", nowMillis);
            out.put("candidates", candidates);
            out.put("counts", counts);
            return out;
        }
    }

    /** GC：dryRun 不改动；非 dryRun 删除 DRAFT/RETIRED 过期版本（tombstone+audit），返回 applied/warnings/errors。 */
    public Map<String, Object> gc(boolean dryRun, String actor) {
        var preview = gcPreview();
        @SuppressWarnings("unchecked")
        var candidates = (List<Map<String, Object>>) preview.get("candidates");
        var out = new LinkedHashMap<String, Object>();
        out.put("dryRun", dryRun);
        out.put("candidates", candidates);
        var applied = new ArrayList<Map<String, Object>>();
        var warnings = new ArrayList<Map<String, Object>>();
        var errors = new ArrayList<Map<String, Object>>();
        out.put("applied", applied);
        out.put("warnings", warnings);
        out.put("errors", errors);
        if (dryRun) return out;
        String who = actor == null || actor.isBlank() ? "admin" : actor;
        for (var c : candidates) {
            String id = String.valueOf(c.get("id"));
            int version = ((Number) c.get("version")).intValue();
            String action = String.valueOf(c.get("action"));
            synchronized (lock) {
                var spec = get(id, version);
                boolean ok = false;
                String err = null;
                if (spec == null) {
                    err = "策略不存在: " + id + "@" + version;
                } else if ("delete".equals(action) && spec.status() != DslStatus.DRAFT) {
                    err = "仅 DRAFT 可删除: " + spec.status().wire();
                } else if ("purge".equals(action) && spec.status() != DslStatus.RETIRED) {
                    err = "仅 RETIRED 可 purge: " + spec.status().wire();
                } else {
                    try {
                        boolean removedNew = deleteVersionFile(id, version);
                        if ("purge".equals(action)) deleteLegacyIfV1(id, version);
                        if (!removedNew) {
                            // 旧单文件视为 v1；仅当确实没有新文件时尝试删旧（DRAFT/RETIRED 旧件通常不存在）
                            Path legacy = version == 1 ? legacyFile(id) : null;
                            if (legacy != null && Files.isRegularFile(legacy)) Files.deleteIfExists(legacy);
                        }
                        cleanupEmptyDir(id);
                        ok = true;
                        long now = System.currentTimeMillis();
                        if ("purge".equals(action)) {
                            var tomb = new LinkedHashMap<String, Object>();
                            tomb.put("id", id);
                            tomb.put("version", version);
                            tomb.put("ref", id + "@" + version);
                            tomb.put("action", "purge");
                            tomb.put("actor", who);
                            tomb.put("ts", now);
                            if (!appendLine(root.resolve("tombstones.jsonl"), tomb)) {
                                warnings.add(warn(id, version, "tombstones.jsonl 写入失败"));
                            }
                            if (!audit("purged", spec, spec.status().wire(), "purged", who)) {
                                warnings.add(warn(id, version, "audit 写入失败"));
                            }
                        } else {
                            if (!audit("deleted", spec, spec.status().wire(), "deleted", who)) {
                                warnings.add(warn(id, version, "audit 写入失败"));
                            }
                        }
                    } catch (IOException e) {
                        err = "删除策略文件失败: " + e.getMessage();
                    }
                }
                var m = new LinkedHashMap<String, Object>(c);
                m.put("ok", ok);
                if (err != null) {
                    m.put("error", err);
                    var em = new LinkedHashMap<String, Object>();
                    em.put("id", id); em.put("version", version); em.put("error", err);
                    errors.add(em);
                }
                if (ok) applied.add(new LinkedHashMap<>(c));
            }
        }
        return out;
    }

    private static Map<String, Object> warn(String id, int version, String msg) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id); m.put("version", version); m.put("warning", msg);
        return m;
    }

    private boolean deleteVersionFile(String id, int version) throws IOException {
        Path f = versionFile(id, version);
        return Files.deleteIfExists(f);
    }

    private void deleteLegacyIfV1(String id, int version) throws IOException {
        if (version == 1) Files.deleteIfExists(legacyFile(id));
    }

    // ── 审计 ─────────────────────────────────────────────

    private boolean audit(String action, StrategySpec s, String oldStatus, String newStatus,
                          String actor) {
        var m = new LinkedHashMap<String, Object>();
        m.put("action", action);
        m.put("id", s.id());
        m.put("version", s.version());
        m.put("status", newStatus);
        m.put("oldStatus", oldStatus);
        m.put("newStatus", newStatus);
        m.put("actor", actor == null || actor.isBlank() ? "system" : actor);
        m.put("ts", System.currentTimeMillis());
        boolean ok = appendLine(auditFile(), m);
        if (!ok) LOG.warn("策略审计写入失败: {} {}@{}", action, s.id(), s.version());
        return ok;
    }

    /** 追加一行 0600 JSONL；首次创建用权限属性原子建文件。失败返回 false。 */
    private static boolean appendLine(Path file, Map<String, Object> line) {
        try {
            Files.createDirectories(file.getParent());
            if (!Files.exists(file)) {
                try {
                    Files.createFile(file, java.nio.file.attribute.PosixFilePermissions
                        .asFileAttribute(java.nio.file.attribute.PosixFilePermissions
                            .fromString("rw-------")));
                } catch (java.nio.file.FileAlreadyExistsException ignored) {
                } catch (UnsupportedOperationException e) {
                    try { Files.createFile(file); } catch (java.nio.file.FileAlreadyExistsException ignored) { }
                }
            }
            Files.writeString(file, JsonUtils.toJson(line) + "\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.APPEND);
            try {
                Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions
                    .fromString("rw-------"));
            } catch (UnsupportedOperationException | IOException ignored) { }
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
