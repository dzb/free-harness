package com.jujin.harness.app.audit;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.tool.ToolAuditEvent;
import com.jujin.harness.agent.tool.ToolAuditSink;
import com.jujin.harness.kernel.DataLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 工具审计 JSONL（D2c-2）：每事件一行、白名单字段；轮转 + 只读查询。
 *
 * <p>默认 {@code audit/tools.jsonl}；{@code audit.tool.maxBytes}（20MB）与
 * {@code audit.tool.keepFiles}（2）控制轮转。写失败 fail-open（只 WARN）。
 */
public final class ToolAudit implements ToolAuditSink {

    private static final Logger LOG = LoggerFactory.getLogger(ToolAudit.class);

    private final Path file;
    private final long maxBytes;
    private final int keepFiles;
    private final Object lock = new Object();
    private final java.util.concurrent.atomic.LongAdder recorded =
        new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder writeFailures =
        new java.util.concurrent.atomic.LongAdder();
    private final java.util.Map<String, java.util.concurrent.atomic.LongAdder> byStatus =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, java.util.concurrent.atomic.LongAdder> byTool =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong lastTimestamp =
        new java.util.concurrent.atomic.AtomicLong();

    public ToolAudit() {
        this(DataLayout.auditDir().resolve("tools.jsonl"),
            longProp("audit.tool.maxBytes", 20L * 1024 * 1024),
            intProp("audit.tool.keepFiles", 2));
    }

    public ToolAudit(Path file, long maxBytes, int keepFiles) {
        this.file = file;
        this.maxBytes = Math.max(1024L, maxBytes);
        this.keepFiles = Math.max(1, keepFiles);
    }

    @Override
    public void emit(ToolAuditEvent event) {
        if (event == null) return;
        try {
            append(line(event));
            recorded.increment();
            lastTimestamp.set(event.timestamp());
            if (event.status() != null) {
                byStatus.computeIfAbsent(event.status().name(),
                    k -> new java.util.concurrent.atomic.LongAdder()).increment();
            }
            if (event.tool() != null && !event.tool().isBlank()) {
                byTool.computeIfAbsent(event.tool(),
                    k -> new java.util.concurrent.atomic.LongAdder()).increment();
            }
        } catch (IOException e) {
            writeFailures.increment();
            LOG.warn("[tool-audit] 写入失败（忽略）: {}", e.getMessage());
        }
    }

    /** 观测快照（不含参数/结果正文）。 */
    public java.util.Map<String, Object> snapshot() {
        var m = new LinkedHashMap<String, Object>();
        m.put("recorded", recorded.sum());
        m.put("writeFailures", writeFailures.sum());
        m.put("lastTimestamp", lastTimestamp.get());
        var status = new LinkedHashMap<String, Object>();
        byStatus.forEach((k, v) -> status.put(k, v.sum()));
        m.put("byStatus", status);
        var tools = new LinkedHashMap<String, Object>();
        byTool.forEach((k, v) -> tools.put(k, v.sum()));
        m.put("byTool", tools);
        try {
            m.put("fileBytes", Files.exists(file) ? Files.size(file) : 0L);
        } catch (IOException e) {
            m.put("fileBytes", 0L);
        }
        int rotated = 0;
        for (int n = 1; n <= keepFiles; n++) {
            if (Files.exists(rotated(n))) rotated++;
        }
        m.put("rotatedFiles", rotated);
        return m;
    }

    /** 测试/嵌入：追加一行原始 JSON（白名单由 {@link #line} 保证）。 */
    void append(String line) throws IOException {
        synchronized (lock) {
            rotateIfNeeded(line.getBytes(StandardCharsets.UTF_8).length + 1L);
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(file, line + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            // 已有文件（升级/崩溃残留）也可能权限过宽：每次写入都收紧，而非只新建时。
            restrictPermissions(file);
        }
    }

    /** 白名单字段（绝不含参数/结果正文）。 */
    static String line(ToolAuditEvent e) {
        var m = new LinkedHashMap<String, Object>();
        m.put("ts", e.timestamp());
        m.put("auditId", e.auditId());
        m.put("session", e.sessionId());
        m.put("tool", e.tool());
        m.put("argsFingerprint", e.argsFingerprint());
        m.put("resourceClass", e.resourceClass() == null ? "" : e.resourceClass().name());
        m.put("sideEffect", e.sideEffect() == null ? "" : e.sideEffect().name());
        m.put("status", e.status() == null ? "" : e.status().name());
        m.put("errorKind", e.errorKind() == null ? "" : e.errorKind());
        m.put("elapsedMs", e.elapsedMs());
        m.put("outputChars", e.outputChars());
        m.put("degraded", e.degraded());
        m.put("legacy", e.legacy());
        m.put("reason", com.jujin.harness.kernel.SecretRedactor.redact(
            e.reason() == null ? "" : e.reason()));
        return JsonUtils.toJson(m);
    }

    private void rotateIfNeeded(long incoming) {
        try {
            if (!Files.exists(file)) return;
            long size = Files.size(file);
            if (size + incoming <= maxBytes) return;
            for (int i = keepFiles; i >= 1; i--) {
                Path target = rotated(i);
                if (i == keepFiles) Files.deleteIfExists(target);
                else if (Files.exists(target)) {
                    Files.move(target, rotated(i + 1),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            Files.move(file, rotated(1),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOG.warn("[tool-audit] 轮转失败（继续写 active）: {}", e.getMessage());
        }
    }

    private Path rotated(int n) {
        return file.resolveSibling("tools." + n + ".jsonl");
    }

    /** 查询（新→旧）：active + 轮转文件；坏行跳过。 */
    public List<Map<String, Object>> query(ToolAuditFilter filter) {
        ToolAuditFilter f = filter == null
            ? new ToolAuditFilter(null, null, null, null, null, null) : filter;
        int limit = f.effectiveLimit();
        var out = new ArrayList<Map<String, Object>>();
        synchronized (lock) {
            for (int n = keepFiles; n >= 1; n--) {
                Path p = rotated(n);
                if (Files.exists(p)) readFile(p, f, out);
            }
            if (Files.exists(file)) readFile(file, f, out);
        }
        out.sort((a, b) -> Long.compare((Long) b.get("ts"), (Long) a.get("ts")));
        return out.size() <= limit ? out : out.subList(0, limit);
    }

    private void readFile(Path p, ToolAuditFilter f, List<Map<String, Object>> out) {
        try {
            for (String raw : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                if (raw == null || raw.isBlank()) continue;
                JsonObject o;
                try {
                    o = JsonUtils.parseObject(raw);
                } catch (RuntimeException e) {
                    continue;   // 坏行跳过
                }
                if (o == null) continue;
                Map<String, Object> item;
                try {
                    item = whitelist(o);
                } catch (RuntimeException e) {
                    continue;   // 合法 JSON 但字段类型错误：按坏行跳过
                }
                if (item == null || !matches(item, f)) continue;
                out.add(item);
            }
        } catch (IOException e) {
            LOG.warn("[tool-audit] 读取 {} 失败（忽略）: {}", p.getFileName(), e.getMessage());
        }
    }

    private static Map<String, Object> whitelist(JsonObject o) {
        Long ts = o.getLong("ts");
        if (ts == null) return null;
        var m = new LinkedHashMap<String, Object>();
        m.put("ts", ts);
        m.put("auditId", str(o, "auditId"));
        m.put("session", str(o, "session"));
        m.put("tool", str(o, "tool"));
        m.put("argsFingerprint", str(o, "argsFingerprint"));
        m.put("resourceClass", str(o, "resourceClass"));
        m.put("sideEffect", str(o, "sideEffect"));
        m.put("status", str(o, "status"));
        m.put("errorKind", str(o, "errorKind"));
        m.put("elapsedMs", o.getLong("elapsedMs") == null ? 0L : o.getLong("elapsedMs"));
        m.put("outputChars", o.getInt("outputChars") == null ? 0 : o.getInt("outputChars"));
        m.put("degraded", Boolean.TRUE.equals(o.getBoolean("degraded")));
        m.put("legacy", Boolean.TRUE.equals(o.getBoolean("legacy")));
        // 旧行也脱敏：历史审计可能含 URL/token 片段
        m.put("reason", com.jujin.harness.kernel.SecretRedactor.redact(str(o, "reason")));
        return m;
    }

    private static String str(JsonObject o, String key) {
        String v = o.getString(key);
        return v == null ? "" : v;
    }

    private static boolean matches(Map<String, Object> item, ToolAuditFilter f) {
        if (f.sessionId() != null && !f.sessionId().isBlank()
                && !f.sessionId().equals(item.get("session"))) return false;
        if (f.tool() != null && !f.tool().isBlank()
                && !f.tool().equals(item.get("tool"))) return false;
        if (f.status() != null && !f.status().isBlank()
                && !f.status().equalsIgnoreCase(String.valueOf(item.get("status")))) return false;
        long ts = (Long) item.get("ts");
        if (f.since() != null && ts < f.since()) return false;
        if (f.until() != null && ts > f.until()) return false;
        return true;
    }

    private static void restrictPermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path,
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统：保持默认
        }
    }

    private static int intProp(String key, int def) {
        try { return Integer.parseInt(System.getProperty(key, String.valueOf(def))); }
        catch (RuntimeException e) { return def; }
    }

    private static long longProp(String key, long def) {
        try { return Long.parseLong(System.getProperty(key, String.valueOf(def))); }
        catch (RuntimeException e) { return def; }
    }
}
