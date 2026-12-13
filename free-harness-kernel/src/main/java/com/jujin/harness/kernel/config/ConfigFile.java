package com.jujin.harness.kernel.config;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.commons.toml.TomlUtils;
import com.jujin.harness.kernel.AtomicWrite;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 应用配置文件的读写单一入口 — 支持 {@code config.json} 与 {@code config.toml}。
 *
 * <p><b>格式选择</b>：同目录下存在 {@code config.toml} 时优先用它；否则用
 * {@code config.json}。两个都在时 TOML 生效、JSON 被忽略（调用方负责提示一次，
 * 避免“改了一个文件却不生效”）。都可由 {@code /setup} 写入：写入当前生效的格式，
 * 不会把一个配置拆成两份。
 *
 * <p><b>解析</b>：JSON 用 Freeway {@code JsonUtils}，TOML 用 Freeway 2.0.2 的
 * {@code TomlUtils}（支持的子集见其类注释；浮点数不在 TOML 子集内，写回时按字符串
 * 输出，读时由配置层做类型转换）。嵌套对象扁平化为点分键，并为嵌套键补
 * {@code UPPER_SNAKE} 别名——与原先 {@code config.json} 的语义一致。
 *
 * <p><b>写回</b>：JSON 一律 pretty JSON（人工可读、方便手工改）；TOML 用简单
 * 表/标量写出；均原子写并设 0600。
 */
public final class ConfigFile {

    public static final String JSON_NAME = "config.json";
    public static final String TOML_NAME = "config.toml";

    public enum Format { JSON, TOML }

    /** 当前生效的配置文件。 */
    public record Active(Path path, Format format) {
        public boolean exists() {
            return path != null && Files.isRegularFile(path);
        }
    }

    private ConfigFile() {}

    public static Path json(Path dir) { return dir.resolve(JSON_NAME); }

    public static Path toml(Path dir) { return dir.resolve(TOML_NAME); }

    /** TOML 优先，其次 JSON（返回路径即使不存在，写入时即创建）。 */
    public static Active resolve(Path dir) {
        Path tom = toml(dir);
        if (Files.isRegularFile(tom)) return new Active(tom, Format.TOML);
        return new Active(json(dir), Format.JSON);
    }

    /** 两个配置文件同时存在（TOML 生效、JSON 被忽略）时为 true。 */
    public static boolean bothPresent(Path dir) {
        return Files.isRegularFile(toml(dir)) && Files.isRegularFile(json(dir));
    }

    /** 读取整棵树（不扁平化）。文件不存在返回空表。 */
    public static Map<String, Object> readTree(Active active) throws IOException {
        if (!active.exists()) return Map.of();
        String text = Files.readString(active.path(), StandardCharsets.UTF_8);
        try {
            if (active.format() == Format.TOML) {
                return TomlUtils.parse(text);
            }
            JsonObject obj = JsonUtils.parseObject(text);
            return obj == null ? Map.of() : obj.toMap();
        } catch (RuntimeException e) {
            throw new IOException(active.path() + ": " + e.getMessage(), e);
        }
    }

    /** 读取并扁平化（点分键 + 嵌套键的 UPPER_SNAKE 别名）。 */
    public static Map<String, String> readFlat(Active active) throws IOException {
        return flatten(readTree(active));
    }

    /**
     * 扁平化：嵌套对象 → {@code a.b}；标量数组 → 逗号串；嵌套路径补
     * {@code A_B} 别名。顶层键原样保留（与历史 JSON 配置行为一致）。
     */
    public static Map<String, String> flatten(Map<String, Object> tree) {
        var out = new LinkedHashMap<String, String>();
        if (tree != null) flattenInto(tree, "", out);
        return out;
    }

    private static void flattenInto(Map<?, ?> map, String prefix, Map<String, String> out) {
        for (var e : map.entrySet()) {
            String key = String.valueOf(e.getKey());
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            Object value = e.getValue();
            if (value instanceof Map<?, ?> nested) {
                flattenInto(nested, path, out);
            } else if (value != null) {
                String s = scalarString(value);
                out.put(path, s);
                if (path.contains(".")) out.putIfAbsent(envStyle(path), s);
            }
        }
    }

    private static String scalarString(Object value) {
        if (value instanceof List<?> list) {
            var parts = new ArrayList<String>();
            for (Object item : list) {
                if (item instanceof Map || item instanceof List) {
                    return JsonUtils.toJson(value);
                }
                parts.add(String.valueOf(item));
            }
            return String.join(",", parts);
        }
        return String.valueOf(value);
    }

    /** {@code diagnosis.debateCompress} → {@code DIAGNOSIS_DEBATE_COMPRESS}. */
    static String envStyle(String key) {
        StringBuilder sb = new StringBuilder();
        for (char c : key.toCharArray()) {
            if (c == '.' || c == '-') sb.append('_');
            else if (Character.isUpperCase(c)) sb.append('_').append(c);
            else sb.append(Character.toUpperCase(c));
        }
        return sb.toString().replaceAll("_+", "_");
    }

    /** 按格式渲染文本（JSON 为 pretty；TOML 为表/标量）。 */
    public static String render(Map<String, Object> tree, Format format) {
        String text = format == Format.TOML ? renderToml(tree) : JsonUtils.toPrettyJson(tree);
        return text.endsWith("\n") ? text : text + "\n";
    }

    /** 写回当前生效的文件（原子写 + 0600）。 */
    public static void write(Active active, Map<String, Object> tree) throws IOException {
        AtomicWrite.writePrivate(active.path(), render(tree, active.format()));
        try {
            Files.setPosixFilePermissions(active.path(),
                PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统：忽略
        }
    }

    // ── TOML 写出（Freeway 解析子集：表、字符串、整数、布尔、字符串数组）──

    private static String renderToml(Map<String, Object> tree) {
        var sb = new StringBuilder();
        writeTable(sb, tree, "");
        return sb.toString();
    }

    private static void writeTable(StringBuilder sb, Map<String, Object> table, String path) {
        for (var e : table.entrySet()) {
            Object v = e.getValue();
            if (v == null || v instanceof Map<?, ?> || v instanceof List<?> list
                && !scalarList(list)) {
                continue;
            }
            sb.append(tomlKey(String.valueOf(e.getKey()))).append(" = ")
              .append(tomlValue(v)).append('\n');
        }
        for (var e : table.entrySet()) {
            Object v = e.getValue();
            if (!(v instanceof Map<?, ?> nested)) continue;
            String child = path.isEmpty() ? String.valueOf(e.getKey())
                : path + "." + e.getKey();
            sb.append('\n').append('[').append(tomlKeyPath(child)).append(']').append('\n');
            @SuppressWarnings("unchecked")
            var map = (Map<String, Object>) nested;
            writeTable(sb, map, child);
        }
    }

    private static boolean scalarList(List<?> list) {
        for (Object item : list) {
            if (item instanceof Map || item instanceof List || item == null) return false;
        }
        return true;
    }

    private static String tomlValue(Object v) {
        if (v instanceof String s) return quote(s);
        if (v instanceof Boolean || v instanceof Integer || v instanceof Long) {
            return String.valueOf(v);
        }
        if (v instanceof List<?> list) {
            var parts = new ArrayList<String>();
            for (Object item : list) parts.add(tomlValue(item));
            return "[" + String.join(", ", parts) + "]";
        }
        if (v instanceof Double || v instanceof Float) {
            // Freeway 的 TOML 子集不接受浮点数：按字符串写出，读侧再做类型转换
            return quote(String.valueOf(v));
        }
        return quote(String.valueOf(v));
    }

    private static String tomlKey(String key) {
        return key.matches("[A-Za-z0-9_-]+") ? key : quote(key);
    }

    private static String tomlKeyPath(String path) {
        var parts = new ArrayList<String>();
        for (String p : path.split("\\.")) parts.add(tomlKey(p));
        return String.join(".", parts);
    }

    private static String quote(String s) {
        var sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }
}
