package com.jujin.harness.factor.dsl;

import com.jujin.freeway.commons.json.JsonObject;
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
    public static final int FIELD_REGISTRY = 1;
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

    private static final class RegistryCorrupt extends RuntimeException {
        RegistryCorrupt(String m) { super(m); }
    }

    private final Path root;
    private final Object lock = new Object();

    public FactorDslRegistry() { this(DataLayout.factorsDir()); }

    public FactorDslRegistry(Path root) { this.root = root; }

    /** 创建 draft（只解析 + 静态校验；同 id 冲突不覆盖）。 */
    public Result createDraft(String id, String name, String description, String source,
                              List<String> tags, String owner) {
        if (!id.matches("[a-z][a-z0-9_]{1,63}")) {
            return Result.error("INVALID_ARGUMENT", "id 必须是 [a-z][a-z0-9_]{1,63}");
        }
        String normalized = source != null
            ? source.replace("\r\n", "\n").replace('\r', '\n') : "";
        FactorAst.ParsedFactor parsed;
        try {
            parsed = FactorDslParser.parse(normalized);
        } catch (FactorAst.DslException e) {
            return Result.error(e.code, e.getMessage(), e.line, e.column);
        }
        if (!parsed.id().equals(id)) {
            return Result.error("INVALID_ARGUMENT",
                "factor 声明 id 与参数不一致: " + parsed.id() + " vs " + id);
        }
        var check = FactorDslChecker.check(parsed);
        if (!check.ok()) {
            var e = check.errors().get(0);
            return Result.error(e.code(), e.message());
        }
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
            } catch (IOException e) {
                return Result.error("STORE_ERROR", "因子写入失败: " + e.getMessage());
            }
            return Result.ok(artifact);
        }
    }

    public DslArtifact get(String id, Integer version) {
        synchronized (lock) {
            List<DslArtifact> all;
            try { all = loadAll(false); } catch (RegistryCorrupt e) { return null; }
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
        return get(raw, version);
    }

    public List<DslArtifact> list(String status, String tag, Integer limit) {
        synchronized (lock) {
            List<DslArtifact> all;
            try { all = loadAll(false); } catch (RegistryCorrupt e) { return List.of(); }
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
        return transition(id, version, DslStatus.DEPRECATED, reason, replacementRef,
            a -> a.withDeprecation(reason, replacementRef, System.currentTimeMillis()));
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

    /** 删除 draft/validated（软删除 tombstone）。 */
    public Result delete(String id, int version) {
        return transition(id, version, DslStatus.DELETED, null, null,
            a -> a.withStatus(DslStatus.DELETED, System.currentTimeMillis()));
    }

    /** 引用索引（预留；本切片为空实现）。 */
    public List<Map<String, Object>> usage(String id) { return List.of(); }

    /** GC 预演（预留；本切片不做清理）。 */
    public Map<String, Object> gcPreview() { return Map.of("candidates", List.of()); }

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
            var next = mutator.apply(cur);
            try {
                writeArtifact(next);
                all.set(index, next);
                writeRegistry(all);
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
