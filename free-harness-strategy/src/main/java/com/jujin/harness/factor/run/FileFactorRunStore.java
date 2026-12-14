package com.jujin.harness.factor.run;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 文件状态存储：status/{runId}.json（0600 原子写，含 FactorRunStatus 全字段）。 */
public final class FileFactorRunStore implements FactorRunStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileFactorRunStore.class);

    private final Path dir;
    private final java.util.Map<String, Object> locks = new java.util.concurrent.ConcurrentHashMap<>();

    public FileFactorRunStore(Path dir) { this.dir = dir; }

    private Object lockFor(String runId) {
        return locks.computeIfAbsent(runId, k -> new Object());
    }

    @Override
    public boolean write(FactorRunStatus status) {
        if (status == null || status.runId() == null
            || !status.runId().matches("[A-Za-z0-9_-]{1,64}")) {
            LOG.warn("[factor-run] 非法 runId，状态拒绝写入: {}", status == null ? null
                : status.runId());
            return false;
        }
        synchronized (lockFor(status.runId())) {
            Path tmp = dir.resolve("." + status.runId() + "." + java.util.UUID.randomUUID()
                + ".tmp");
            try {
                Files.createDirectories(dir);
                Files.writeString(tmp, toJson(status) + "\n", StandardCharsets.UTF_8);
                try {
                    Files.setPosixFilePermissions(tmp, java.util.Set.of(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
                } catch (UnsupportedOperationException ignored) { }
                try {
                    Files.move(tmp, file(status.runId()),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file(status.runId()),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                return true;
            } catch (IOException e) {
                LOG.warn("[factor-run] 状态写入失败 {}: {}", status.runId(), e.getMessage());
                return false;
            } finally {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
            }
        }
    }

    @Override
    public FactorRunStatus read(String runId) {
        if (runId == null || !runId.matches("[A-Za-z0-9_-]{1,64}")) return null;
        Path file = file(runId);
        if (!Files.isRegularFile(file)) return null;
        try {
            var parsed = fromJson(JsonUtils.parseObject(
                Files.readString(file, StandardCharsets.UTF_8)));
            // 串文件防御：文件内容 runId 必须与请求一致。
            return parsed != null && runId.equals(parsed.runId()) ? parsed : null;
        } catch (RuntimeException | IOException e) {
            return null;
        }
    }

    @Override
    public List<FactorRunStatus> latest(int limit) {
        if (!Files.isDirectory(dir)) return List.of();
        int lim = Math.max(1, limit);
        var out = new ArrayList<FactorRunStatus>();
        try (var files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .toList()) {
                var st = read(f.getFileName().toString().replace(".json", ""));
                if (st != null) out.add(st);
            }
        } catch (IOException e) {
            return List.of();
        }
        out.sort(Comparator.comparingLong((FactorRunStatus s) ->
            Math.max(s.startedAt(), s.finishedAt())).reversed());
        return out.size() <= lim ? out : out.subList(0, lim);
    }

    private Path file(String runId) { return dir.resolve(runId + ".json"); }

    static String toJson(FactorRunStatus s) {
        var m = new LinkedHashMap<String, Object>();
        m.put("runId", s.runId());
        m.put("factorRef", s.factorRef() == null ? "" : s.factorRef());
        m.put("state", s.state() == null ? "" : s.state().wire());
        m.put("progress", s.progress());
        m.put("rows", s.rows());
        m.put("dates", s.dates());
        m.put("coverage", s.coverage());
        m.put("error", s.error() == null ? "" : s.error());
        m.put("startedAt", s.startedAt());
        m.put("finishedAt", s.finishedAt());
        return JsonUtils.toJson(m);
    }

    static FactorRunStatus fromJson(JsonObject o) {
        if (o == null) return null;
        var state = parseState(o.getString("state"));
        if (state == null) return null;
        return new FactorRunStatus(
            o.getString("runId"),
            o.getString("factorRef"),
            state,
            num(o.get("progress")),
            o.getLong("rows") == null ? 0 : o.getLong("rows"),
            o.getInt("dates") == null ? 0 : o.getInt("dates"),
            num(o.get("coverage")),
            o.getString("error") == null ? "" : o.getString("error"),
            o.getLong("startedAt") == null ? 0 : o.getLong("startedAt"),
            o.getLong("finishedAt") == null ? 0 : o.getLong("finishedAt"));
    }

    private static FactorRunState parseState(String wire) {
        if (wire == null || wire.isBlank()) return null;
        try {
            return FactorRunState.valueOf(wire.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static double num(Object v) {
        return v instanceof Number n ? n.doubleValue() : 0;
    }
}
