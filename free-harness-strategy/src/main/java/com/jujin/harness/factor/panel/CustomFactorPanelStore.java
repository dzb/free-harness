package com.jujin.harness.factor.panel;

import com.jujin.harness.factor.dsl.DslArtifact;
import com.jujin.harness.factor.dsl.DslStatus;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.kernel.FactorPanelRevision;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 自定义因子面板存储（E5a）：key 由因子版本/源码 hash/DSL 版本/字段版本/参数/universe/
 * 数据修订共同决定；按日期 JSON 文件 0600 原子读写。
 */
public class CustomFactorPanelStore {

    /** 面板 key：任一维度变化都必须重新计算。 */
    public record PanelKey(
        String factorRef,
        int version,
        String sourceHash,
        int dslVersion,
        int fieldRegistry,
        String paramsHash,
        String universe,
        String dataRevision
    ) {}

    private final Path root;
    private final FactorDslRegistry registry;
    private final Supplier<String> dataRevision;

    /** 默认构造：factors/values/panels + 当前因子修订（与 FactorRunService 同路径）。 */
    public CustomFactorPanelStore() {
        this(DataLayout.factorsDir().resolve("values").resolve("panels"),
            new FactorDslRegistry(DataLayout.factorsDir()),
            () -> FactorPanelRevision.current(DataLayout.runtimeDir()));
    }

    public CustomFactorPanelStore(Path root, FactorDslRegistry registry,
                                  Supplier<String> dataRevisionSupplier) {
        this.root = root;
        this.registry = registry;
        this.dataRevision = dataRevisionSupplier == null ? () -> "r0" : dataRevisionSupplier;
    }

    /** 解析因子并计算面板 key（不含数据执行）。 */
    public PanelKey key(String factorRef, Map<String, Object> params, String universe) {
        DslArtifact artifact = registry.resolve(factorRef);
        if (artifact == null) throw new IllegalArgumentException("因子不存在: " + factorRef);
        String paramsHash = paramsHash(params);
        return new PanelKey("custom:" + artifact.id() + "@" + artifact.version(),
            artifact.version(), artifact.sourceHash(),
            artifact.dslVersion(), artifact.fieldRegistry(), paramsHash,
            universe == null || universe.isBlank() ? "CN"
                : universe.strip().toUpperCase(java.util.Locale.ROOT),
            dataRevision.get());
    }

    /** 参数 hash（与面板 key 同口径）：params canonical JSON（键排序）的 SHA-256；null=空。 */
    public static String paramsHash(Map<String, Object> params) {
        return sha256(com.jujin.freeway.commons.json.JsonUtils.toJson(
            new java.util.TreeMap<>(params == null ? Map.of() : params)));
    }

    public void write(PanelKey key, String date, Map<String, Double> values) {
        if (key == null || !validDate(date)) {
            throw new IllegalArgumentException("key/date 非法");
        }
        try {
            Path dir = keyDir(key);
            java.nio.file.Files.createDirectories(dir);
            com.jujin.harness.kernel.AtomicWrite.writePrivate(
                dir.resolve(date + ".json"),
                com.jujin.freeway.commons.json.JsonUtils.toJson(
                    values == null ? Map.of() : values) + "\n");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("面板写入失败: " + e.getMessage(), e);
        }
    }

    public Map<String, Double> read(PanelKey key, String date) {
        if (key == null || !validDate(date)) return Map.of();
        Path file = keyDir(key).resolve(date + ".json");
        if (!java.nio.file.Files.isRegularFile(file)) return Map.of();
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                java.nio.file.Files.readString(file, StandardCharsets.UTF_8));
            var out = new java.util.LinkedHashMap<String, Double>();
            for (String k : o.keySet()) {
                Object v = o.get(k);
                if (v instanceof Number n) out.put(k, n.doubleValue());
            }
            return Map.copyOf(out);
        } catch (RuntimeException | java.io.IOException e) {
            return Map.of();
        }
    }

    public boolean has(PanelKey key, String date) {
        if (key == null || !validDate(date)) return false;
        return java.nio.file.Files.isRegularFile(keyDir(key).resolve(date + ".json"));
    }

    /** 删除某 key/date 面板（失败静默 false；空目录顺带清理）。 */
    public boolean delete(PanelKey key, String date) {
        if (key == null || !validDate(date)) return false;
        Path dir = keyDir(key);
        try {
            boolean deleted = java.nio.file.Files.deleteIfExists(dir.resolve(date + ".json"));
            try (var files = java.nio.file.Files.list(dir)) {
                if (files.findAny().isEmpty()) java.nio.file.Files.deleteIfExists(dir);
            } catch (java.io.IOException ignored) { }
            return deleted;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    Path keyDir(PanelKey key) {
        String material = key.factorRef() + "|" + key.version() + "|" + key.sourceHash()
            + "|" + key.dslVersion() + "|" + key.fieldRegistry() + "|" + key.paramsHash()
            + "|" + key.universe() + "|" + key.dataRevision();
        return root.resolve(sha256(material));
    }

    private static boolean validDate(String date) {
        if (date == null || !date.matches("\\d{4}-\\d{2}-\\d{2}")) return false;
        try {
            java.time.LocalDate.parse(date);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 绑定的因子注册表（参数校验/面板 key 解析共用；可能为 null）。 */
    public FactorDslRegistry registry() { return registry; }

    protected Path root() { return root; }

    static String sha256(String text) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(text.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
