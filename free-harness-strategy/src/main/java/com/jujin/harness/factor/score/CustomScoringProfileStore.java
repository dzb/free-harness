package com.jujin.harness.factor.score;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.strategy.Factor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 自定义评分画像存储：factors/profiles/{id}.json（0600 原子写）。
 */
public final class CustomScoringProfileStore {

    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) { super(message); }
    }

    private final Path root;

    public CustomScoringProfileStore() {
        this(DataLayout.factorsDir().resolve("profiles"));
    }

    public CustomScoringProfileStore(Path root) { this.root = root; }

    public CustomScoringProfile create(CustomScoringProfile profile) throws IOException {
        validate(profile);
        Files.createDirectories(root);
        Path file = root.resolve(profile.id() + ".json");
        // 先写完整临时文件，再用硬链接原子发布到目标（目标存在则失败，不会覆盖；
        // 不直接写目标，避免失败留下空/半截文件）。
        Path tmp = root.resolve("." + profile.id() + "." + UUID.randomUUID() + ".tmp");
        try {
            AtomicWrite.writePrivate(tmp, JsonUtils.toJson(toMap(profile)) + "\n");
            try {
                Files.createLink(file, tmp);
            } catch (java.nio.file.FileAlreadyExistsException e) {
                throw new ConflictException("画像 id 已存在: " + profile.id());
            } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
                if (Files.exists(file)) throw new ConflictException("画像 id 已存在: " + profile.id());
                // 文件系统不支持硬链接：退化为无 REPLACE 的普通 move（绝不覆盖）。
                try {
                    Files.move(tmp, file);
                } catch (java.nio.file.FileAlreadyExistsException e2) {
                    throw new ConflictException("画像 id 已存在: " + profile.id());
                }
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        return profile;
    }

    /** 覆盖已有画像（不存在 → 返回 null）。 */
    public CustomScoringProfile update(CustomScoringProfile profile) throws IOException {
        validate(profile);
        Path file = root.resolve(profile.id() + ".json");
        if (!Files.isRegularFile(file)) return null;
        AtomicWrite.writePrivate(file, JsonUtils.toJson(toMap(profile)) + "\n");
        return profile;
    }

    /** 删除画像；返回是否存在。 */
    public boolean delete(String id) {
        if (id == null || !id.matches("[a-z][a-z0-9_-]{1,63}")) return false;
        try {
            return Files.deleteIfExists(root.resolve(id + ".json"));
        } catch (IOException e) {
            return false;
        }
    }

    public CustomScoringProfile get(String id) {
        if (id == null || !id.matches("[a-z][a-z0-9_-]{1,63}")) return null;
        Path file = root.resolve(id + ".json");
        if (!Files.isRegularFile(file)) return null;
        try {
            var o = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            return fromMap(o);
        } catch (Exception e) {
            return null;
        }
    }

    public List<CustomScoringProfile> list() {
        if (!Files.isDirectory(root)) return List.of();
        try (var files = Files.list(root)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".json"))
                .map(p -> get(p.getFileName().toString().replace(".json", "")))
                .filter(java.util.Objects::nonNull)
                .sorted(Comparator.comparing(CustomScoringProfile::id))
                .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** 校验：id/name/weights（非空、key 合法、weight 有限且非 0）。 */
    public static void validate(CustomScoringProfile profile) {
        if (profile == null) throw new IllegalArgumentException("profile 不能为空");
        String id = profile.id();
        if (id == null || !id.matches("[a-z][a-z0-9_-]{1,63}")) {
            throw new IllegalArgumentException("id 必须是 [a-z][a-z0-9_-]{1,63}");
        }
        String name = profile.name();
        if (name == null || name.isBlank() || name.length() > 80) {
            throw new IllegalArgumentException("name 长度需在 1-80");
        }
        var weights = profile.weights();
        if (weights == null || weights.isEmpty()) {
            throw new IllegalArgumentException("weights 不能为空");
        }
        for (var e : weights.entrySet()) {
            String key = e.getKey();
            Double w = e.getValue();
            if (key == null || key.isBlank()) throw new IllegalArgumentException("权重键为空");
            if (w == null || !Double.isFinite(w) || w == 0) {
                throw new IllegalArgumentException("权重必须有限且非 0: " + key);
            }
            if (!key.startsWith("custom:")) {
                try {
                    Factor.valueOf(key.strip().toUpperCase(java.util.Locale.ROOT));
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("未知权重键: " + key);
                }
            } else if (!key.matches("custom:[a-z][a-z0-9_]{1,63}@\\d+")) {
                throw new IllegalArgumentException("custom 权重键格式应为 custom:<id>@vN: " + key);
            }
        }
    }

    private static Map<String, Object> toMap(CustomScoringProfile p) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", p.id());
        m.put("name", p.name());
        m.put("weights", p.weights());
        return m;
    }

    private static CustomScoringProfile fromMap(JsonObject o) {
        String id = o.getString("id");
        String name = o.getString("name");
        var weights = new LinkedHashMap<String, Double>();
        if (o.getObject("weights") != null) {
            for (String k : o.getObject("weights").keySet()) {
                Object v = o.getObject("weights").get(k);
                if (v instanceof Number n) weights.put(k, n.doubleValue());
            }
        }
        var profile = new CustomScoringProfile(id, name, weights);
        validate(profile);
        return profile;
    }

    /** 画像指纹：id + weights 的稳定 SHA-256（64 位小写 hex）；键序无关、不含 name。 */
    public static String fingerprint(CustomScoringProfile profile) {
        if (profile == null) throw new IllegalArgumentException("profile 不能为空");
        if (profile.id() == null || profile.id().isBlank()) {
            throw new IllegalArgumentException("profile id 不能为空");
        }
        var sb = new StringBuilder();
        appendField(sb, "id", profile.id());
        var weights = profile.weights() == null ? Map.<String, Double>of() : profile.weights();
        var entries = weights.entrySet().stream()
            .sorted(Map.Entry.comparingByKey()).toList();
        sb.append("weights:").append(entries.size()).append('[');
        for (var e : entries) {
            appendField(sb, "k", e.getKey());
            appendField(sb, "v", e.getValue() == null ? null : Double.toString(e.getValue()));
        }
        sb.append(']');
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var hex = new StringBuilder();
            for (byte b : d) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void appendField(StringBuilder sb, String name, String value) {
        sb.append(name).append(':');
        if (value == null) sb.append("null;");
        else sb.append(value.length()).append(':').append(value).append(';');
    }
}
