package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Date-keyed fund flow cache for point-in-time backtest replay.
 * Files: {@code ~/.free-agent/market/fundflow/{bucket}/{code}.jsonl} — 按 code 哈希分 256 桶。
 * Each line: {"date":"2026-06-25","ts":"...","content":"..."}
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class FundFlowCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(FundFlowCache.class);

    private final Path dir;

    /** 每代码资金流缓存行数上限 — 快照语义，约 8 个月滚动窗口。 */
    private static final int MAX_FUNDFLOW_LINES = 200;

    @com.jujin.freeway.ioc.annotation.Inject
    public FundFlowCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/fundflow");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** Append fund flow data for a stock on a specific date. 滚动保留最新 {@value #MAX_FUNDFLOW_LINES} 行。 */
    public void append(String code, String content, LocalDate date) {
        if (content == null || content.isBlank()) return;

        // 一次性迁移旧平面文件（回测历史数据）→ 分片桶
        migrateLegacyOnce(code);

        String line = "{\"date\":\"" + date + "\",\"ts\":\"" + Instant.now()
            + "\",\"content\":\"" + DataUtils.escapeJson(content) + "\"}";
        appendRollingAsync(file(code), List.of(line), MAX_FUNDFLOW_LINES);
    }

    /** Earliest fund flow date. Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        Optional<LocalDate> r = readSerialized(() -> earliestDateUnsafe(code));
        return r != null ? r : Optional.empty();
    }

    private Optional<LocalDate> earliestDateUnsafe(String code) {
        Path f = effectiveFile(code);
        if (!Files.exists(f)) return Optional.empty();
        LocalDate earliest = null;
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
                if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("date");
                if (ds != null) {
                    var date = LocalDate.parse(ds);
                    if (earliest == null || date.isBefore(earliest)) earliest = date;
                }
            }
        } catch (Exception ignored) {}
        return earliest != null ? Optional.of(earliest) : Optional.empty();
    }

    /** Latest stored fund-flow date. */
    public Optional<LocalDate> latestDate(String code) {
        Optional<LocalDate> r = readSerialized(() -> latestDateUnsafe(code));
        return r != null ? r : Optional.empty();
    }

    private Optional<LocalDate> latestDateUnsafe(String code) {
        Path f = effectiveFile(code);
        if (!Files.exists(f)) return Optional.empty();
        LocalDate latest = null;
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
                if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("date");
                if (ds != null) {
                    var date = LocalDate.parse(ds);
                    if (latest == null || date.isAfter(latest)) latest = date;
                }
            }
        } catch (Exception ignored) {}
        return latest != null ? Optional.of(latest) : Optional.empty();
    }

    /** Query fund flow data as-of a specific date. */
    public List<String> query(String code, LocalDate asOf) {
        List<String> results = readSerialized(() -> queryUnsafe(code, asOf));
        return results != null ? results : List.of();
    }

    private List<String> queryUnsafe(String code, LocalDate asOf) {
        var dated = new ArrayList<java.util.Map.Entry<LocalDate, String>>();
        Path f = effectiveFile(code);
        if (!Files.exists(f)) return List.of();
        try (var lines = Files.lines(f)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("date");
                    if (ds != null) {
                        var date = LocalDate.parse(ds);
                        if (!date.isAfter(asOf))
                            dated.add(java.util.Map.entry(date, obj.getString("content")));
                    }
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("FundFlowCache query failed for {}: {}", code, e.getMessage());
        }
        dated.sort(java.util.Map.Entry.comparingByKey());
        return dated.stream().map(java.util.Map.Entry::getValue).toList();
    }

    /**
     * 最近一次写入（抓取）时间 — 用于持久缓存新鲜度判断。
     * 优先读行内 {@code ts} 字段（新格式）；旧行缺 ts 时回退到文件 mtime。
     */
    public Optional<Instant> latestTs(String code) {
        Optional<Instant> r = readSerialized(() -> latestTsUnsafe(code));
        return r != null ? r : Optional.empty();
    }

    private Optional<Instant> latestTsUnsafe(String code) {
        Path f = effectiveFile(code);
        if (!Files.exists(f)) return Optional.empty();
        try (var lines = Files.lines(f)) {
            String last = null;
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (!line.isBlank()) last = line;
            }
            if (last != null) {
                JsonObject obj = JsonUtils.parseObject(last);
                String ts = obj.getString("ts");
                if (ts != null && !ts.isBlank()) {
                    var parsed = DataUtils.toInstant(ts);
                    if (parsed.isPresent()) return parsed;
                }
            }
        } catch (Exception ignored) {}
        try {
            return Optional.of(Files.getLastModifiedTime(f).toInstant());
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 分片文件路径 — 按 code 哈希分 256 桶，避免全市场数千文件堆在单目录。
     * 桶号由 {@link String#hashCode()} 派生，跨 JVM 稳定。
     */
    private Path file(String code) {
        return dir.resolve(bucket(code)).resolve(code + ".jsonl");
    }

    /** 旧版单目录布局路径 — 兼容回测历史数据（未迁移前读取回退用）。 */
    private Path legacyFile(String code) {
        return dir.resolve(code + ".jsonl");
    }

    /** 读路径：优先分片文件，缺失时回退旧平面文件。须在串行化 executor 内调用。 */
    private Path effectiveFile(String code) {
        Path sharded = file(code);
        return Files.exists(sharded) ? sharded : legacyFile(code);
    }

    /**
     * 旧版平面文件 → 分片桶一次性迁移。回测点时间重放依赖历史资金流，首次分片写入时
     * 把旧文件搬进桶里避免历史丢失。幂等。
     */
    private void migrateLegacyOnce(String code) {
        runSerialized(() -> {
            Path legacy = legacyFile(code);
            Path sharded = file(code);
            if (!Files.exists(legacy) || Files.exists(sharded)) return;
            try {
                Files.createDirectories(sharded.getParent());
                Files.move(legacy, sharded);
                LOG.info("FundFlowCache migrated {} → {}", legacy.getFileName(),
                    sharded.getParent().getFileName() + "/" + sharded.getFileName());
            } catch (IOException e) {
                LOG.warn("FundFlowCache legacy migration failed for {}: {}", code, e.getMessage());
            }
        });
    }

    private static String bucket(String code) {
        return String.format("%02x", (code.hashCode() & 0x7fffffff) % 256);
    }
}
