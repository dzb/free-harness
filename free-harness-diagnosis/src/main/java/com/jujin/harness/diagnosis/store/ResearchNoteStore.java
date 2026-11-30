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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 研究笔记 — 自由文本的 append-only 记录（与结构化的 thesis 账本互补）。
 *
 * <p>thesis 回答"论点是什么、还成不成立"；笔记回答"今天看到了什么、当时的判断是什么"。
 * 一条笔记可挂在某只股票上（code 可空），支持标题与标签，按时间倒序读取。
 *
 * <p>路径：{@code $HARNESS_DATA_DIR/notes/notes.jsonl}（用户级私有，单文件追加）。
 * 损坏行跳过，不影响历史。
 */
public final class ResearchNoteStore {

    private final Path file;
    private final AtomicLong seq = new AtomicLong();

    @com.jujin.freeway.ioc.annotation.Inject
    public ResearchNoteStore() { this(DataLayout.dataRoot().resolve("notes/notes.jsonl")); }

    /** 单测构造。 */
    public ResearchNoteStore(Path file) {
        this.file = file;
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
        } catch (Exception ignored) { }
    }

    /** 追加一条笔记；text 必填。返回落盘记录。 */
    public synchronized Map<String, Object> append(String code, String title, String text,
                                                   List<String> tags) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("text required");
        String now = Instant.now().toString();
        var rec = new LinkedHashMap<String, Object>();
        rec.put("id", now + "-" + seq.incrementAndGet());
        rec.put("ts", now);
        if (code != null && !code.isBlank()) rec.put("code", code.strip().toUpperCase());
        if (title != null && !title.isBlank()) rec.put("title", title.strip());
        rec.put("text", text.strip());
        if (tags != null && !tags.isEmpty()) rec.put("tags", List.copyOf(tags));
        try {
            Files.writeString(file, JsonUtils.toJson(rec) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            throw new IllegalStateException("笔记写入失败: " + e.getMessage(), e);
        }
        return rec;
    }

    /** 最近 N 条（新→旧）；code 非空时只取该股。 */
    public synchronized List<Map<String, Object>> recent(int limit, String code) {
        var out = new ArrayList<Map<String, Object>>();
        if (!Files.isRegularFile(file)) return out;
        int max = Math.max(1, Math.min(500, limit));
        String want = code == null || code.isBlank() ? null : code.strip().toUpperCase();
        try {
            var lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0 && out.size() < max; i--) {
                var m = parse(lines.get(i));
                if (m == null) continue;
                if (want != null && !want.equals(String.valueOf(m.get("code")))) continue;
                out.add(m);
            }
        } catch (Exception ignored) { }
        return out;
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
}
