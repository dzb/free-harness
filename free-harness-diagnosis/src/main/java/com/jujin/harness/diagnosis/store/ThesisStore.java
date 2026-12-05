package com.jujin.harness.diagnosis.store;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.DataLayout;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 结构化投资论点账本（thesis）— 每只股票一份可修订的论点，append-only JSONL 真源。
 *
 * <p>与长期记忆（自由文本）和诊断账本（引擎产出）分开：thesis 是**人/agent 的研究契约**，
 * 字段固定（假设/证据/反证/催化剂/失效条件/目标价/状态），可被催化剂日历与复盘消费。
 *
 * <p>路径：{@code $HARNESS_DATA_DIR/thesis/{CODE}.jsonl}（用户级私有）。每次保存追加一个
 * revision（revision 递增），读取取最后一行；损坏行跳过并不影响历史。
 */
public final class ThesisStore {

    private final Path dir;

    @com.jujin.freeway.ioc.annotation.Inject
    public ThesisStore() { this(DataLayout.dataRoot().resolve("thesis")); }

    /** 单测构造。 */
    public ThesisStore(Path dir) {
        this.dir = dir;
        try { Files.createDirectories(dir); } catch (Exception ignored) { }
    }

    /** 追加一次修订；fields 至少含 code。返回落盘后的完整记录。 */
    public synchronized Map<String, Object> save(Map<String, Object> fields) {
        String code = str(fields.get("code"));
        if (code == null || code.isBlank()) throw new IllegalArgumentException("code required");
        var previous = latest(code);
        int next = previous.map(m -> asInt(m.get("revision")) + 1).orElse(1);
        // 部分更新：先继承上一版，否则省略字段会被清空、已结案条目会被重新激活。
        var rec = new LinkedHashMap<String, Object>();
        previous.ifPresent(rec::putAll);
        rec.putAll(fields);
        rec.put("code", code);
        rec.put("revision", next);
        String now = Instant.now().toString();
        rec.putIfAbsent("createdAt", now);
        rec.put("updatedAt", now);
        rec.putIfAbsent("status", "active");
        append(code, rec);
        return rec;
    }

    /** 结案/失效：追加一条 status + outcome 的修订。 */
    public synchronized Map<String, Object> close(String code, String status, String outcome) {
        var latest = latest(code).orElseThrow(
            () -> new IllegalArgumentException("无该股 thesis: " + code));
        var rec = new LinkedHashMap<>(latest);
        rec.put("status", status == null || status.isBlank() ? "closed" : status);
        if (outcome != null && !outcome.isBlank()) rec.put("outcome", outcome);
        rec.remove("revision");
        rec.remove("updatedAt");
        return save(rec);
    }

    /** 某股最新修订。 */
    public synchronized Optional<Map<String, Object>> latest(String code) {
        Path f = file(code);
        if (!Files.isRegularFile(f)) return Optional.empty();
        try {
            var lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0; i--) {
                var m = parse(lines.get(i));
                if (m != null) return Optional.of(m);
            }
        } catch (Exception ignored) { }
        return Optional.empty();
    }

    /** 全量最新（每码一条，按 updatedAt 倒序）。 */
    public synchronized List<Map<String, Object>> latestAll(int limit) {
        var out = new ArrayList<Map<String, Object>>();
        if (!Files.isDirectory(dir)) return out;
        try (var files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList()) {
                String code = f.getFileName().toString().replace(".jsonl", "");
                latest(code).ifPresent(out::add);
            }
        } catch (Exception ignored) { }
        out.sort(Comparator.comparing(
            (Map<String, Object> m) -> str(m.get("updatedAt")) == null ? "" : str(m.get("updatedAt")))
            .reversed());
        int max = Math.max(1, Math.min(200, limit));
        return out.size() <= max ? out : out.subList(0, max);
    }

    private void append(String code, Map<String, Object> rec) {
        try {
            Files.writeString(file(code), JsonUtils.toJson(rec) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            throw new IllegalStateException("thesis 写入失败: " + e.getMessage(), e);
        }
    }

    private Path file(String code) {
        String safe = code == null ? "UNKNOWN" : code.toUpperCase().replaceAll("[^0-9A-Z_]", "_");
        return dir.resolve(safe + ".jsonl");
    }

    private static Map<String, Object> parse(String line) {
        if (line == null || line.isBlank()) return null;
        try {
            JsonObject o = JsonUtils.parseObject(line);
            return o != null ? new LinkedHashMap<>(o.toMap()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(Object v) { return v != null ? String.valueOf(v) : null; }

    private static int asInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        try { return v != null ? Integer.parseInt(String.valueOf(v)) : 0; } catch (Exception e) { return 0; }
    }
}
