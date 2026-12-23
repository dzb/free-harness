package com.jujin.harness.factor.dsl;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 因子 DSL 注册表（文档 dsl-lifecycle）：版本分配 + 状态机 + 文件存储。
 *
 * <p>存储：{@code factors/custom/{id}/vN.json} + {@code factors/registry.json}；
 * 文件 0600、原子写；版本分配在进程内 synchronized（单用户平台）。
 */
public final class FactorDslRegistry {

    public static final int LANGUAGE_VERSION = 1;
    public static final int FIELD_REGISTRY = 2; // v2: volume normalized to shares across boards
    public static final int MAX_LIST = 100;

    public record Result(boolean ok, DslArtifact artifact, String code, String message,
                         int line, int column) {
        public static Result ok(DslArtifact a) { return new Result(true, a, null, null, 0, 0); }
        public static Result error(String code, String message) {
            return new Result(false, null, code, message, 0, 0);
        }
        public static Result error(String code, String message, int line, int column) {
            return new Result(false, null, code, message, line, column);
        }
    }

    /** registry.json 损坏且 artifact 也无法重建时抛出；读路径必须 fail-closed，不能伪装成空/不存在。 */
    public static final class RegistryCorrupt extends RuntimeException {
        RegistryCorrupt(String m) { super(m); }
    }

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(FactorDslRegistry.class);

    private final Path root;
    private final Object lock = new Object();

    public FactorDslRegistry() { this(DataLayout.factorsDir()); }

    public FactorDslRegistry(Path root) { this.root = root; }

    private record SourceCheck(String normalized, String errorCode, String message,
                               int line, int column) {
        boolean ok() { return errorCode == null; }
    }

    /** Shared parse/static-validation path for createDraft/createVersion. */
    private SourceCheck checkSource(String id, String source) {
        if (!id.matches("[a-z][a-z0-9_]{1,63}")) {
            return new SourceCheck(null, "INVALID_ARGUMENT",
                "id 必须是 [a-z][a-z0-9_]{1,63}", 0, 0);
        }
        String normalized = source != null
            ? source.replace("\r\n", "\n").replace('\r', '\n') : "";
        FactorAst.ParsedFactor parsed;
        try {
            parsed = FactorDslParser.parse(normalized);
        } catch (FactorAst.DslException e) {
            return new SourceCheck(normalized, e.code, e.getMessage(), e.line, e.column);
        }
        if (!parsed.id().equals(id)) {
            return new SourceCheck(normalized, "INVALID_ARGUMENT",
                "factor 声明 id 与参数不一致: " + parsed.id() + " vs " + id, 0, 0);
        }
        var check = FactorDslChecker.check(parsed);
        if (!check.ok()) {
            var e = check.errors().get(0);
            return new SourceCheck(normalized, e.code(), e.message(), e.line(), e.column());
        }
        return new SourceCheck(normalized, null, null, 0, 0);
    }

    /** 创建 draft（只解析 + 静态校验；同 id 冲突不覆盖）。 */
    public Result createDraft(String id, String name, String description, String source,
                              List<String> tags, String owner) {
        var sc = checkSource(id, source);
        if (!sc.ok()) return Result.error(sc.errorCode(), sc.message(), sc.line(), sc.column());
        String normalized = sc.normalized();
        synchronized (lock) {
            List<DslArtifact> existing;
            try {
                existing = loadAll(true);
            } catch (RegistryCorrupt e) {
                return Result.error("STORE_ERROR", e.getMessage());
            }
            if (existing.stream().anyMatch(a -> a.id().equals(id)
                    && a.status() != DslStatus.DELETED && a.status() != DslStatus.PURGED)) {
                return Result.error("CONFLICT", "因子 id 已存在: " + id);
            }
            int version = existing.stream().filter(a -> a.id().equals(id))
                .mapToInt(DslArtifact::version).max().orElse(0) + 1;
            long now = System.currentTimeMillis();
            var artifact = new DslArtifact(DslKind.FACTOR, LANGUAGE_VERSION, FIELD_REGISTRY,
                id, version, DslStatus.DRAFT, name == null ? "" : name,
                description == null ? "" : description,
                tags == null ? List.of() : List.copyOf(tags),
                normalized, hash(normalized), owner == null ? "" : owner,
                now, now, null, null, null);
            try {
                writeArtifact(artifact);
                existing.add(artifact);
                writeRegistry(existing);
                audit("created", artifact, null, artifact.status().wire(), null);
            } catch (IOException e) {
                return Result.error("STORE_ERROR", "因子写入失败: " + e.getMessage());
            }
            return Result.ok(artifact);
        }
    }

    /**
     * 为已有 id 创建下一版本的 DRAFT。与 factor_create 的 initial-only 语义分开：
     * 已有未完成 draft 时冲突；旧版本状态与 unpinned 解析不受影响（新版本需显式引用）。
     */
    public Result createVersion(String id, String name, String description, String source,
                                List<String> tags, String owner) {
        var sc = checkSource(id, source);
        if (!sc.ok()) return Result.error(sc.errorCode(), sc.message(), sc.line(), sc.column());
        synchronized (lock) {
            List<DslArtifact> existing;
            try { existing = loadAll(true); }
            catch (RegistryCorrupt e) { return Result.error("STORE_ERROR", e.getMessage()); }
            var same = existing.stream().filter(a -> a.id().equals(id)).toList();
            if (same.isEmpty()) return Result.error("NOT_FOUND", "因子不存在: " + id);
            if (same.stream().anyMatch(a -> a.status() == DslStatus.DRAFT)) {
                return Result.error("CONFLICT", "该因子已有未完成 draft，请先处理: " + id);
            }
            int version = same.stream().mapToInt(DslArtifact::version).max().orElse(0) + 1;
            long now = System.currentTimeMillis();
            var artifact = new DslArtifact(DslKind.FACTOR, LANGUAGE_VERSION, FIELD_REGISTRY,
                id, version, DslStatus.DRAFT, name == null ? "" : name,
                description == null ? "" : description,
                tags == null ? List.of() : List.copyOf(tags),
                sc.normalized(), hash(sc.normalized()), owner == null ? "" : owner,
                now, now, null, null, null);
            try {
                writeArtifact(artifact);
                existing.add(artifact);
                writeRegistry(existing);
                audit("created", artifact, null, artifact.status().wire(), null);
            } catch (IOException e) {
                return Result.error("STORE_ERROR", "因子写入失败: " + e.getMessage());
            }
            return Result.ok(artifact);
        }
    }

    public DslArtifact get(String id, Integer version) {
        synchronized (lock) {
            List<DslArtifact> all = loadAll(false);
            if (version != null) {
                return all.stream().filter(a -> a.id().equals(id) && a.version() == version)
                    .findFirst().orElse(null);
            }
            return all.stream().filter(a -> a.id().equals(id))
                .max(Comparator.comparingInt(DslArtifact::version)).orElse(null);
        }
    }

    /** 解析 factorId：id 或 custom:id@version。 */
    public DslArtifact resolve(String factorId) {
        if (factorId == null || factorId.isBlank()) return null;
        String raw = factorId.strip();
        if (raw.startsWith("custom:")) raw = raw.substring("custom:".length());
        Integer version = null;
        int at = raw.lastIndexOf('@');
        if (at > 0) {
            try { version = Integer.parseInt(raw.substring(at + 1)); }
            catch (NumberFormatException e) { return null; }
            raw = raw.substring(0, at);
        }
        var a = get(raw, version);
        return a != null && a.status() == DslStatus.PURGED ? null : a;
    }

    public List<DslArtifact> list(String status, String tag, Integer limit) {
        synchronized (lock) {
            List<DslArtifact> all = loadAll(false);
            DslStatus st = DslStatus.parse(status);
            return all.stream()
                .filter(a -> st == null || a.status() == st)
                .filter(a -> tag == null || tag.isBlank() || a.tags().contains(tag))
                .sorted(Comparator.comparingLong(DslArtifact::updatedAt).reversed())
                .limit(Math.max(1, Math.min(MAX_LIST, limit == null ? 20 : limit)))
                .toList();
        }
    }

    /** 校验成功：draft → validated（记录 validationId）。 */
    public Result markValidated(String id, int version, String validationId) {
        return transition(id, version, DslStatus.VALIDATED, null, null,
            a -> a.withValidation(validationId, System.currentTimeMillis()));
    }

    public Result publish(String id, int version) {
        return transition(id, version, DslStatus.PUBLISHED, null, null,
            "validated,deprecated",
            a -> a.withStatus(DslStatus.PUBLISHED, System.currentTimeMillis()));
    }

    public Result deprecate(String id, int version, String reason, String replacementRef) {
        if (reason == null || reason.isBlank()) {
            return Result.error("INVALID_ARGUMENT", "deprecate 需要 reason");
        }
        return transition(id, version, DslStatus.DEPRECATED, reason.strip(), replacementRef,
            a -> a.withDeprecation(reason.strip(), replacementRef, System.currentTimeMillis()));
    }

    public Result disable(String id, int version) {
        return transition(id, version, DslStatus.DISABLED, null, null,
            a -> a.withStatus(DslStatus.DISABLED, System.currentTimeMillis()));
    }

    /** 仅 disabled → published，且必须携带最近一次校验 id（文档要求重新校验）。 */
    public Result restore(String id, int version, String validationId) {
        if (validationId == null || validationId.isBlank()) {
            return Result.error("INVALID_ARGUMENT", "restore 需要 validationId");
        }
        return transition(id, version, DslStatus.PUBLISHED, null, null,
            "disabled,deprecated",
            a -> a.withStatusAndValidation(DslStatus.PUBLISHED, validationId,
                System.currentTimeMillis()));
    }

    public Result retire(String id, int version) {
        return transition(id, version, DslStatus.RETIRED, null, null,
            a -> a.withStatus(DslStatus.RETIRED, System.currentTimeMillis()));
    }

    /** 删除 draft/validated（软删除 tombstone）；有 active 引用拒绝（transition 锁内原子检查）。 */
    public Result delete(String id, int version) {
        return transition(id, version, DslStatus.DELETED, null, null,
            a -> a.withStatus(DslStatus.DELETED, System.currentTimeMillis()));
    }

    // ── 引用索引（usage）──────────────────────────────────

    /** 审计文件：factors 同级 audit/factors.jsonl（root 无 parent 时 root/audit/factors.jsonl）。 */
    public Path auditFile() {
        Path parent = root.toAbsolutePath().getParent();
        return (parent == null ? root : parent).resolve("audit").resolve("factors.jsonl");
    }

    /** Validation report directory (same scope as registry root; not source code). */
    public Path validationReportFile(String validationId) {
        if (validationId == null || !validationId.matches("v-[0-9a-f]{16,64}")) {
            throw new IllegalArgumentException("非法 validationId");
        }
        return root.resolve("validations").resolve(validationId + ".json");
    }

    public void saveValidationReport(String validationId, Map<String, Object> report) throws IOException {
        Path file = validationReportFile(validationId);
        AtomicWrite.writePrivate(file, JsonUtils.toPrettyJson(report) + "\n");
    }

    public java.util.Optional<Map<String, Object>> validationReport(String validationId) {
        try {
            Path file = validationReportFile(validationId);
            if (!Files.isRegularFile(file)) return java.util.Optional.empty();
            var obj = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (obj == null) return java.util.Optional.empty();
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) obj.toMap();
            return java.util.Optional.of(map);
        } catch (Exception e) {
            return java.util.Optional.empty();
        }
    }

    private Path usageDir() { return root.resolve("usage"); }

    private Path usageFile(String id) { return usageDir().resolve(id + ".json"); }

    private static String normalizeRef(FactorDslRegistry reg, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("无效因子引用: " + raw);
        }
        var a = reg.resolve(raw);
        if (a == null) throw new IllegalArgumentException("因子引用不存在: " + raw);
        return "custom:" + a.id() + "@" + a.version();
    }

    private List<Map<String, Object>> readUsageEntries(String id) {
        Path f = usageFile(id);
        if (!Files.isRegularFile(f)) return new ArrayList<>();
        try {
            var o = JsonUtils.parseObject(Files.readString(f, StandardCharsets.UTF_8));
            var out = new ArrayList<Map<String, Object>>();
            var arr = o != null ? o.getArray("entries") : null;
            if (arr != null) {
                for (Object e : arr.toList()) {
                    if (e instanceof Map<?, ?> m) {
                        @SuppressWarnings("unchecked") var mm = (Map<String, Object>) m;
                        out.add(new LinkedHashMap<>(mm));
                    }
                }
            }
            return out;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private void writeUsageEntries(String id, List<Map<String, Object>> entries) throws IOException {
        Files.createDirectories(usageDir());
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("entries", entries);
        AtomicWrite.writePrivate(usageFile(id), JsonUtils.toPrettyJson(m) + "\n");
    }

    private String idOfRef(String ref) {
        String raw = ref.startsWith("custom:") ? ref.substring("custom:".length()) : ref;
        int at = raw.lastIndexOf('@');
        return at > 0 ? raw.substring(0, at) : raw;
    }

    /** 校验并归一 refs（无效/不存在即抛 IAE）；供 profile store 写文件前调用。 */
    public void validateUsageRefs(List<String> factorRefs) {
        if (factorRefs == null) return;
        for (String r : factorRefs) normalizeRef(this, r);
    }

    /**
     * 登记引用。factorRefs 接受 custom:id@vN / id / id@vN（归一为 custom:id@vN）；
     * 无效/不存在 ref 抛 IllegalArgumentException（写前校验）。
     * active=true：按 subjectKind+subjectRef 替换 active 集合（提供当前全部 active refs；
     * 被移除的 active 置 false 保留 historical）。active=false：只 upsert historical，
     * 不影响其他 active。
     * 写入失败 fail-closed：按快照恢复本次已写/改的 usage 文件并抛 IllegalStateException。
     */
    public void recordUsage(String subjectKind, String subjectRef, List<String> factorRefs,
                            boolean active) {
        if (subjectKind == null || subjectKind.isBlank() || subjectRef == null
            || subjectRef.isBlank()) {
            throw new IllegalArgumentException("subjectKind/subjectRef 不能为空");
        }
        var normalized = new LinkedHashSet<String>();
        if (factorRefs != null) {
            for (String r : factorRefs) normalized.add(normalizeRef(this, r));
        }
        long now = System.currentTimeMillis();
        synchronized (lock) {
            var byId = new LinkedHashMap<String, List<String>>();
            for (String ref : normalized) byId.computeIfAbsent(idOfRef(ref), k -> new ArrayList<>()).add(ref);
            var planned = new LinkedHashMap<String, List<Map<String, Object>>>();
            var snapshots = new LinkedHashMap<String, String>(); // null value = 原不存在
            if (active) {
                var allIds = new LinkedHashSet<String>(byId.keySet());
                if (Files.isDirectory(usageDir())) {
                    try (var files = Files.list(usageDir())) {
                        for (Path f : files.toList()) {
                            String n = f.getFileName().toString();
                            if (n.endsWith(".json")) allIds.add(n.substring(0, n.length() - 5));
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException("读取 usage 目录失败: " + e.getMessage(), e);
                    }
                }
                for (String id : allIds) {
                    var entries = readUsageEntries(id);
                    var refsForId = new LinkedHashSet<>(byId.getOrDefault(id, List.of()));
                    boolean changed = false;
                    var matched = new LinkedHashSet<String>();
                    for (var e : entries) {
                        if (subjectKind.equals(e.get("subjectKind"))
                            && subjectRef.equals(e.get("subjectRef"))
                            && e.get("ref") instanceof String r) {
                            matched.add(r);
                            if (refsForId.contains(r)) {
                                e.put("active", true);
                                e.put("lastSeenAt", now);
                                changed = true;
                            } else if (Boolean.TRUE.equals(e.get("active"))) {
                                e.put("active", false);
                                changed = true;
                            }
                        }
                    }
                    for (String r : refsForId) {
                        if (matched.contains(r)) continue;
                        var e = new LinkedHashMap<String, Object>();
                        e.put("ref", r);
                        e.put("subjectKind", subjectKind);
                        e.put("subjectRef", subjectRef);
                        e.put("active", true);
                        e.put("firstSeenAt", now);
                        e.put("lastSeenAt", now);
                        entries.add(e);
                        changed = true;
                    }
                    if (changed) {
                        planned.put(id, entries);
                        snapshots.put(id, rawSnapshot(id));
                    }
                }
            } else {
                for (var group : byId.entrySet()) {
                    String id = group.getKey();
                    var entries = readUsageEntries(id);
                    boolean changed = false;
                    for (String ref : group.getValue()) {
                        Map<String, Object> found = null;
                        for (var e : entries) {
                            if (ref.equals(e.get("ref")) && subjectKind.equals(e.get("subjectKind"))
                                && subjectRef.equals(e.get("subjectRef"))) {
                                found = e;
                                break;
                            }
                        }
                        if (found != null) {
                            found.put("lastSeenAt", now);
                            changed = true;
                        } else {
                            var e = new LinkedHashMap<String, Object>();
                            e.put("ref", ref);
                            e.put("subjectKind", subjectKind);
                            e.put("subjectRef", subjectRef);
                            e.put("active", false);
                            e.put("firstSeenAt", now);
                            e.put("lastSeenAt", now);
                            entries.add(e);
                            changed = true;
                        }
                    }
                    if (changed) {
                        planned.put(id, entries);
                        snapshots.put(id, rawSnapshot(id));
                    }
                }
            }
            var written = new ArrayList<String>();
            try {
                for (var e : planned.entrySet()) {
                    writeUsageEntries(e.getKey(), e.getValue());
                    written.add(e.getKey());
                }
            } catch (IOException | RuntimeException e) {
                for (String id : written) restoreSnapshot(id, snapshots.get(id));
                throw new IllegalStateException("使用登记写入失败: " + e.getMessage(), e);
            }
        }
    }

    private String rawSnapshot(String id) {
        Path f = usageFile(id);
        if (!Files.isRegularFile(f)) return null;
        try {
            return Files.readString(f, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取 usage 快照失败: " + e.getMessage(), e);
        }
    }

    private void restoreSnapshot(String id, String raw) {
        try {
            if (raw == null) Files.deleteIfExists(usageFile(id));
            else AtomicWrite.writePrivate(usageFile(id), raw);
        } catch (IOException e) {
            LOG.warn("恢复 usage 快照失败（{}）: {}", id, e.getMessage());
        }
    }

    /** 扁平引用记录（该 factor id 全部版本，含 active/historical）。 */
    public List<Map<String, Object>> usage(String id) {
        synchronized (lock) {
            var out = new ArrayList<Map<String, Object>>();
            for (var e : readUsageEntries(id)) out.add(new LinkedHashMap<>(e));
            return out;
        }
    }

    /** 某版本使用报告：{ref, active:[{kind,ref}], historical:[{kind,ref}], lastUsedAt}。 */
    public Map<String, Object> usageReport(String id, Integer version) {
        synchronized (lock) {
            int ver = version != null ? version : 0;
            if (version == null) {
                var latest = get(id, null);
                ver = latest != null ? latest.version() : 0;
            }
            String ref = "custom:" + id + "@" + ver;
            var active = new ArrayList<Map<String, Object>>();
            var historical = new ArrayList<Map<String, Object>>();
            long lastUsed = -1L;
            for (var e : readUsageEntries(id)) {
                if (!ref.equals(e.get("ref"))) continue;
                var item = new LinkedHashMap<String, Object>();
                item.put("kind", e.get("subjectKind"));
                item.put("ref", e.get("subjectRef"));
                if (Boolean.TRUE.equals(e.get("active"))) active.add(item);
                else historical.add(item);
                if (e.get("lastSeenAt") instanceof Number n && n.longValue() > lastUsed) {
                    lastUsed = n.longValue();
                }
            }
            var out = new LinkedHashMap<String, Object>();
            out.put("ref", ref);
            out.put("active", active);
            out.put("historical", historical);
            out.put("lastUsedAt", lastUsed < 0 ? null
                : java.time.Instant.ofEpochMilli(lastUsed).toString());
            return out;
        }
    }

    public boolean hasActiveUsage(String id, int version) {
        synchronized (lock) {
            String ref = "custom:" + id + "@" + version;
            for (var e : readUsageEntries(id)) {
                if (ref.equals(e.get("ref")) && Boolean.TRUE.equals(e.get("active"))) return true;
            }
            return false;
        }
    }

    // ── GC / purge ───────────────────────────────────────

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

    /** GC 预演：按状态保留期 + 无 active 引用生成候选。 */
    public Map<String, Object> gcPreview() { return gcPreview(System.currentTimeMillis()); }

    public Map<String, Object> gcPreview(long nowMillis) {
        long draftDays = daysProp("factor.gc.draftDays", 90);
        long validatedDays = daysProp("factor.gc.validatedDays", 180);
        long deprecatedDays = daysProp("factor.gc.deprecatedDays", 365);
        long retiredDays = daysProp("factor.gc.retiredDays", 730);
        long deletedDays = daysProp("factor.gc.deletedDays", 730);
        synchronized (lock) {
            List<DslArtifact> all = loadAll(false);
            var candidates = new ArrayList<Map<String, Object>>();
            long cDelete = 0, cRetire = 0, cPurge = 0;
            var sorted = new ArrayList<>(all);
            sorted.sort(Comparator.comparing(DslArtifact::id).thenComparingInt(DslArtifact::version));
            for (var a : sorted) {
                long keepDays;
                String action;
                switch (a.status()) {
                    case DRAFT -> { keepDays = draftDays; action = "delete"; }
                    case VALIDATED -> { keepDays = validatedDays; action = "delete"; }
                    case DEPRECATED -> { keepDays = deprecatedDays; action = "retire"; }
                    case RETIRED -> { keepDays = retiredDays; action = "purge"; }
                    case DELETED -> { keepDays = deletedDays; action = "purge"; }
                    default -> { continue; }
                }
                long ageMs = Math.max(0L, nowMillis - a.updatedAt());
                long ageDays = ageMs / 86_400_000L;
                if (ageDays < keepDays) continue;
                if (hasActiveUsage(a.id(), a.version())) continue;
                var c = new LinkedHashMap<String, Object>();
                c.put("id", a.id());
                c.put("version", a.version());
                c.put("ref", "custom:" + a.id() + "@" + a.version());
                c.put("status", a.status().wire());
                c.put("action", action);
                c.put("ageDays", ageDays);
                c.put("reason", a.status().wire() + " 超过保留期 " + keepDays + " 天且无 active 引用");
                candidates.add(c);
                switch (action) {
                    case "delete" -> cDelete++;
                    case "retire" -> cRetire++;
                    default -> cPurge++;
                }
            }
            var counts = new LinkedHashMap<String, Object>();
            counts.put("delete", cDelete);
            counts.put("retire", cRetire);
            counts.put("purge", cPurge);
            var out = new LinkedHashMap<String, Object>();
            out.put("generatedAt", nowMillis);
            out.put("candidates", candidates);
            out.put("counts", counts);
            return out;
        }
    }

    /** GC：dryRun 只预览；非 dryRun 依次执行 delete/retire/purge 候选，返回 {dryRun,candidates,applied,warnings,errors}。 */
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
        for (var c : candidates) {
            String id = String.valueOf(c.get("id"));
            int version = ((Number) c.get("version")).intValue();
            String action = String.valueOf(c.get("action"));
            if ("purge".equals(action)) {
                var po = purgeOne(id, version, actor);
                for (var w : po.warnings) {
                    var wm = new LinkedHashMap<String, Object>();
                    wm.put("id", id); wm.put("version", version); wm.put("warning", w);
                    warnings.add(wm);
                }
                for (var er : po.errors) {
                    var em = new LinkedHashMap<String, Object>();
                    em.put("id", id); em.put("version", version); em.put("error", er);
                    errors.add(em);
                }
                var m = new LinkedHashMap<String, Object>(c);
                m.put("ok", po.ok);
                if (!po.ok && !po.errors.isEmpty()) m.put("error", po.errors.get(0));
                applied.add(m);
            } else {
                FactorDslRegistry.Result r = "retire".equals(action)
                    ? retire(id, version) : delete(id, version);
                var m = new LinkedHashMap<String, Object>(c);
                m.put("ok", r.ok());
                if (!r.ok()) {
                    m.put("code", r.code());
                    var em = new LinkedHashMap<String, Object>();
                    em.put("id", id); em.put("version", version); em.put("code", r.code());
                    em.put("error", r.message());
                    errors.add(em);
                }
                applied.add(m);
            }
        }
        return out;
    }

    private List<Map<String, Object>> purgeCandidates() {
        var preview = gcPreview();
        @SuppressWarnings("unchecked")
        var candidates = (List<Map<String, Object>>) preview.get("candidates");
        var out = new ArrayList<Map<String, Object>>();
        for (var c : candidates) {
            if ("purge".equals(c.get("action"))) out.add(new LinkedHashMap<>(c));
        }
        return out;
    }

    /** purge：只处理 retired/deleted 过期且无 active；dryRun 不改动。 */
    public Map<String, Object> purge(boolean dryRun, String actor) {
        var candidates = purgeCandidates();
        var out = new LinkedHashMap<String, Object>();
        out.put("dryRun", dryRun);
        out.put("candidates", candidates);
        var purged = new ArrayList<Map<String, Object>>();
        var warnings = new ArrayList<Map<String, Object>>();
        var errors = new ArrayList<Map<String, Object>>();
        out.put("purged", purged);
        out.put("warnings", warnings);
        out.put("errors", errors);
        if (dryRun) return out;
        for (var c : candidates) {
            String id = String.valueOf(c.get("id"));
            int version = ((Number) c.get("version")).intValue();
            var po = purgeOne(id, version, actor);
            for (var w : po.warnings) {
                var wm = new LinkedHashMap<String, Object>();
                wm.put("id", id); wm.put("version", version); wm.put("warning", w);
                warnings.add(wm);
            }
            for (var er : po.errors) {
                var em = new LinkedHashMap<String, Object>();
                em.put("id", id); em.put("version", version); em.put("error", er);
                errors.add(em);
            }
            if (po.ok) purged.add(new LinkedHashMap<>(c));
        }
        return out;
    }

    private record PurgeOutcome(boolean ok, java.util.List<String> warnings,
                                java.util.List<String> errors) { }

    /**
     * 单版本 purge：无 active 阻断；先读取并删除 artifact 文件（失败即返回且不改 registry、
     * 不写 tombstone）→ 写无源码 PURGED registry（失败尝试恢复 artifact 文件）→ 追加
     * tombstones.jsonl + audit（失败记入 warnings）。
     */
    private PurgeOutcome purgeOne(String id, int version, String actor) {
        synchronized (lock) {
            var warnings = new java.util.ArrayList<String>();
            var errors = new java.util.ArrayList<String>();
            if (hasActiveUsage(id, version)) {
                errors.add("因子存在 active 引用，不能 purge: custom:" + id + "@" + version);
                return new PurgeOutcome(false, warnings, errors);
            }
            ArrayList<DslArtifact> all;
            try { all = new ArrayList<>(loadAll(true)); }
            catch (RegistryCorrupt e) {
                errors.add("registry 损坏: " + e.getMessage());
                return new PurgeOutcome(false, warnings, errors);
            }
            int index = -1;
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).id().equals(id) && all.get(i).version() == version) index = i;
            }
            if (index < 0) {
                errors.add("因子不存在: " + id + "@" + version);
                return new PurgeOutcome(false, warnings, errors);
            }
            var cur = all.get(index);
            if (cur.status() != DslStatus.RETIRED && cur.status() != DslStatus.DELETED) {
                errors.add("仅 retired/deleted 可 purge: " + cur.status().wire());
                return new PurgeOutcome(false, warnings, errors);
            }
            Path artifactFile = root.resolve("custom").resolve(id).resolve("v" + version + ".json");
            byte[] saved = null;
            boolean existed = false;
            try {
                if (Files.isRegularFile(artifactFile)) {
                    saved = Files.readAllBytes(artifactFile);
                    existed = true;
                }
            } catch (IOException e) {
                errors.add("读取 artifact 失败: " + e.getMessage());
                return new PurgeOutcome(false, warnings, errors);
            }
            try {
                Files.deleteIfExists(artifactFile);
            } catch (IOException e) {
                errors.add("删除 artifact 失败: " + e.getMessage());
                return new PurgeOutcome(false, warnings, errors);
            }
            try {
                Path dir = artifactFile.getParent();
                if (Files.isDirectory(dir)) {
                    try (var fs = Files.list(dir)) {
                        if (fs.findAny().isEmpty()) Files.deleteIfExists(dir);
                    }
                }
            } catch (IOException ignored) { }
            long now = System.currentTimeMillis();
            long sourceLen = cur.source() == null ? 0 : cur.source().length();
            var next = cur.withPurged(now);
            all.set(index, next);
            try {
                writeRegistry(all);
            } catch (IOException e) {
                if (existed && saved != null) {
                    try {
                        AtomicWrite.writePrivate(artifactFile,
                            new String(saved, StandardCharsets.UTF_8));
                    } catch (IOException re) {
                        LOG.warn("purge registry 写失败后恢复 artifact 失败（{}@{}）: {}",
                            id, version, re.getMessage());
                        errors.add("恢复 artifact 失败: " + re.getMessage());
                    }
                }
                errors.add("registry 写入失败: " + e.getMessage());
                return new PurgeOutcome(false, warnings, errors);
            }
            try {
                if (!appendLine(root.resolve("tombstones.jsonl"), tombstone(next, actor, now))) {
                    warnings.add("tombstones.jsonl 写入失败");
                }
            } catch (RuntimeException e) {
                warnings.add("tombstones.jsonl 写入失败: " + e.getMessage());
            }
            if (!audit("purged", next, cur.status().wire(), "purged", "gc purge", actor,
                sourceLen)) {
                warnings.add("audit 写入失败");
            }
            return new PurgeOutcome(true, warnings, errors);
        }
    }

    private static Map<String, Object> tombstone(DslArtifact a, String actor, long ts) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", a.id());
        m.put("version", a.version());
        m.put("ref", a.ref());
        m.put("sourceHash", a.sourceHash());
        m.put("status", "purged");
        m.put("actor", actor == null ? "system" : actor);
        m.put("ts", ts);
        return m;
    }

    // ── 审计 ─────────────────────────────────────────────

    private boolean audit(String action, DslArtifact a, String oldStatus, String newStatus,
                          String reason) {
        return audit(action, a, oldStatus, newStatus, reason, null,
            a.source() == null ? 0 : a.source().length());
    }

    private boolean audit(String action, DslArtifact a, String oldStatus, String newStatus,
                          String reason, String actor, long sourceLen) {
        var m = new LinkedHashMap<String, Object>();
        m.put("action", action);
        m.put("id", a.id());
        m.put("version", a.version());
        m.put("ref", a.ref());
        m.put("sourceHash", a.sourceHash());
        m.put("oldStatus", oldStatus);
        m.put("newStatus", newStatus);
        m.put("reason", reason);
        m.put("ts", System.currentTimeMillis());
        m.put("actor", actor != null && !actor.isBlank() ? actor
            : (a.owner() != null && !a.owner().isBlank() ? a.owner() : "system"));
        m.put("sourceLength", sourceLen);
        boolean ok = appendLine(auditFile(), m);
        if (!ok) LOG.warn("因子审计写入失败: {} {}@{}", action, a.id(), a.version());
        return ok;
    }

    /** 追加一行 0600 JSONL；首次创建用权限属性原子建文件（避免宽松短暂窗口）。失败返回 false。 */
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

    private void auditAuditForTarget(DslStatus target, DslArtifact next, String oldStatus,
                                     String reason, String allowedFrom) {
        String action = switch (target) {
            case VALIDATED -> "validated";
            case PUBLISHED -> (allowedFrom != null && allowedFrom.contains("disabled"))
                ? "restored" : "published";
            case DEPRECATED -> "deprecated";
            case DISABLED -> "disabled";
            case RETIRED -> "retired";
            case DELETED -> "deleted";
            case PURGED -> "purged";
            default -> target.wire();
        };
        audit(action, next, oldStatus, target.wire(), reason);
    }

    private Result transition(String id, int version, DslStatus target, String reason,
                              String replacement,
                              java.util.function.UnaryOperator<DslArtifact> mutator) {
        return transition(id, version, target, reason, replacement, null, mutator);
    }

    private Result transition(String id, int version, DslStatus target, String reason,
                              String replacement, String allowedFrom,
                              java.util.function.UnaryOperator<DslArtifact> mutator) {
        synchronized (lock) {
            ArrayList<DslArtifact> all;
            try { all = new ArrayList<>(loadAll(true)); }
            catch (RegistryCorrupt e) { return Result.error("STORE_ERROR", e.getMessage()); }
            int index = -1;
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).id().equals(id) && all.get(i).version() == version) index = i;
            }
            if (index < 0) return Result.error("NOT_FOUND", "因子不存在: " + id + "@" + version);
            var cur = all.get(index);
            String allowed = allowedFrom != null ? allowedFrom : switch (target) {
                case VALIDATED -> "draft";
                case PUBLISHED -> "validated";
                case DEPRECATED -> "published";
                case DISABLED -> "published,deprecated";
                case RETIRED -> "deprecated";
                case DELETED -> "draft,validated";
                default -> "";
            };
            if (!List.of(allowed.split(",")).contains(cur.status().wire())) {
                return Result.error("INVALID_ARGUMENT", "非法状态转换: "
                    + cur.status().wire() + " → " + target.wire());
            }
            if (target == DslStatus.RETIRED || target == DslStatus.DELETED) {
                if (hasActiveUsage(cur.id(), cur.version())) {
                    return Result.error("IN_USE", "因子存在 active 引用，不能 "
                        + target.wire() + ": custom:" + cur.id() + "@" + cur.version());
                }
            }
            var next = mutator.apply(cur);
            try {
                writeArtifact(next);
                all.set(index, next);
                writeRegistry(all);
                auditAuditForTarget(target, next, cur.status().wire(), reason, allowed);
            } catch (IOException e) {
                return Result.error("STORE_ERROR", "状态写入失败: " + e.getMessage());
            }
            return Result.ok(next);
        }
    }

    // ── 存储 ─────────────────────────────────────────────

    /**
     * @param repair true = 写路径（create/transition）允许把重建结果落盘；
     *               false = 只读路径（get/list/validate）绝不写 registry。
     */
    private List<DslArtifact> loadAll(boolean repair) {
        Path index = root.resolve("registry.json");
        if (!Files.isRegularFile(index)) return new ArrayList<>();
        try {
            var parsed = JsonUtils.parseObject(Files.readString(index, StandardCharsets.UTF_8));
            var arr = parsed.getArray("factors");
            var out = new ArrayList<DslArtifact>();
            if (arr != null) {
                for (Object o : arr.toList()) {
                    if (o instanceof Map<?, ?> m) {
                        @SuppressWarnings("unchecked")
                        var map = (Map<String, Object>) m;
                        var a = DslArtifact.fromMap(map);
                        if (a != null) out.add(a);
                    }
                }
            }
            return out;
        } catch (Exception e) {
            var rebuilt = rebuildFromArtifacts();
            if (!rebuilt.isEmpty()) {
                if (repair) {
                    try { writeRegistry(rebuilt); } catch (IOException ignored) { }
                }
                return rebuilt;
            }
            throw new RegistryCorrupt("registry.json 损坏且无 artifact 可重建");
        }
    }

    private List<DslArtifact> rebuildFromArtifacts() {
        var out = new ArrayList<DslArtifact>();
        Path custom = root.resolve("custom");
        if (!Files.isDirectory(custom)) return out;
        try (var dirs = Files.list(custom)) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                try (var files = Files.list(dir)) {
                    for (Path f : files.filter(p -> p.getFileName().toString().matches("v\\d+\\.json"))
                            .toList()) {
                        try {
                            var m = JsonUtils.parseObject(Files.readString(f,
                                StandardCharsets.UTF_8)).toMap();
                            var a = DslArtifact.fromMap(m);
                            if (a != null) out.add(a);
                        } catch (Exception ignored) { }
                    }
                }
            }
        } catch (IOException e) {
            return out;
        }
        return out;
    }

    private void writeRegistry(List<DslArtifact> all) throws IOException {
        Files.createDirectories(root);
        var arr = new ArrayList<Object>();
        for (var a : all) arr.add(a.toMap());
        var m = new LinkedHashMap<String, Object>();
        m.put("factors", arr);
        AtomicWrite.writePrivate(root.resolve("registry.json"), JsonUtils.toPrettyJson(m) + "\n");
    }

    private void writeArtifact(DslArtifact a) throws IOException {
        Path dir = root.resolve("custom").resolve(a.id());
        Files.createDirectories(dir);
        Path file = dir.resolve("v" + a.version() + ".json");
        AtomicWrite.writePrivate(file, JsonUtils.toPrettyJson(a.toMap()) + "\n");
    }

    static String hash(String source) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(source.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder("sha256:");
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "sha256:" + UUID.randomUUID();
        }
    }
}
