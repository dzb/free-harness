package com.jujin.harness.market.cache;

import com.jujin.harness.market.DataUtils;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 按日期键的 per-code JSONL 缓存基类 — 收敛读取侧骨架。
 *
 * <p>统一提供：目录初始化、分片路径（256 桶）+ 旧平面文件迁移/回退、
 * as-of 行读取、日期扫描与 {@code ts} 新鲜度探测。子类只需实现写入(append)
 * 与字段提取；日期语义差异（首行/末行 vs 最小/最大）由子类以 reducer 表达。
 */
public abstract class DateCacheBase extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(DateCacheBase.class);

    protected final Path dir;

    protected DateCacheBase(Path baseDir, String subDir) {
        this.dir = baseDir.resolve(subDir);
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** 缓存目录（覆盖报告扫描用；分片布局下子目录由调用方决定是否下钻）。 */
    public Path directory() { return dir; }

    /** 分片存储（按 code 哈希分 256 桶）— 默认平铺，分片子类覆写开启。 */
    protected boolean sharded() { return false; }

    /**
     * 分片文件路径 — 按 code 哈希分 256 桶目录，避免全市场数千个文件堆在同一目录
     * （目录扫描慢、文件系统压力大）。桶号由 {@link String#hashCode()} 派生，跨 JVM 稳定。
     */
    protected Path file(String code) {
        return sharded()
            ? dir.resolve(bucket(code)).resolve(code + ".jsonl")
            : dir.resolve(code + ".jsonl");
    }

    /** 旧版单目录布局路径 — 兼容回测历史数据（未迁移前读取回退用）。 */
    protected Path legacyFile(String code) {
        return dir.resolve(code + ".jsonl");
    }

    /** 读路径：优先分片文件，缺失时回退旧平面文件（历史回测数据）。须在串行化 executor 内调用。 */
    protected Path effectiveFile(String code) {
        if (!sharded()) return file(code);
        Path sharded = file(code);
        return Files.exists(sharded) ? sharded : legacyFile(code);
    }

    /**
     * 旧版平面文件 → 分片桶一次性迁移。回测点时间重放依赖历史数据，首次分片写入时
     * 把旧文件搬进桶里避免历史丢失。幂等：旧文件不存在或桶文件已存在则跳过。
     */
    protected void migrateLegacyOnce(String code) {
        if (!sharded()) return;
        runSerialized(() -> {
            Path legacy = legacyFile(code);
            Path sharded = file(code);
            if (!Files.exists(legacy) || Files.exists(sharded)) return;
            try {
                Files.createDirectories(sharded.getParent());
                Files.move(legacy, sharded);
                LOG.info("{} migrated {} → {}", getClass().getSimpleName(),
                    legacy.getFileName(), sharded.getParent().getFileName() + "/" + sharded.getFileName());
            } catch (IOException e) {
                LOG.warn("{} legacy migration failed for {}: {}", getClass().getSimpleName(), code, e.getMessage());
            }
        });
    }

    /**
     * 读取数据行（跳过 schema header 行）。header 版本与当前不一致时返回 {@code null}
     * （调用方视为无数据 → 触发重新抓取）；无 header 的存量文件视为 v1 数据，
     * 当前 schemaVersion &gt; 1 时同样返回 {@code null}。须在串行化 executor 内调用。
     */
    protected List<String> dataLines(Path f) {
        if (!Files.exists(f)) return List.of();
        try {
            var lines = Files.readAllLines(f);
            var out = new ArrayList<String>(lines.size());
            boolean sawHeader = false;
            for (String raw : lines) {
                String s = raw.strip();
                if (s.isBlank()) continue;
                if (!sawHeader && s.startsWith(SCHEMA_HEADER_PREFIX)) {
                    if (!s.equals(schemaHeader())) return null; // 版本不匹配 → 缓存过期
                    sawHeader = true;
                    continue;
                }
                out.add(s);
            }
            // 无 header 存量文件 = v1 数据；当前版本 >1 时视为不兼容
            if (!sawHeader && schemaVersion() > 1) return null;
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 查询 as-of 前（含当日）的行 — 提取字段后按行序返回 {@code (date, value)} 对，
     * 排序语义由子类决定（行序本身、或按日期重排）。
     */
    protected List<Map.Entry<LocalDate, String>> datedEntries(
            String code, LocalDate asOf, Function<JsonObject, String> extract) {
        var result = readSerialized(() -> {
            var entries = new ArrayList<Map.Entry<LocalDate, String>>();
            Path f = effectiveFile(code);
            List<String> lines = dataLines(f);
            if (lines == null) return entries; // 缓存 schema 过期 → 视为无数据
            for (String line : lines) {
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (obj == null) continue;
                    String ds = obj.getString("date");
                    if (ds != null) {
                        var date = LocalDate.parse(ds);
                        if (!date.isAfter(asOf)) {
                            String v = extract.apply(obj);
                            if (v != null) entries.add(new AbstractMap.SimpleEntry<>(date, v));
                        }
                    }
                } catch (Exception ignored) {}
            }
            return entries;
        });
        return result != null ? result : List.of();
    }

    /**
     * 扫描全部行的日期并归约 — 语义由 reducer 决定：
     * {@code (a,b)->a} 取首行 / {@code (a,b)->b} 取末行（追加有序）、
     * 或按大小取 min/max（追加乱序时）。
     */
    protected Optional<LocalDate> scanDates(String code, BinaryOperator<LocalDate> reducer) {
        Optional<LocalDate> r = readSerialized(() -> {
            Path f = effectiveFile(code);
            List<String> lines = dataLines(f);
            if (lines == null) return Optional.<LocalDate>empty(); // 缓存 schema 过期 → 视为无数据
            LocalDate best = null;
            for (String line : lines) {
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (obj == null) continue;
                    String ds = obj.getString("date");
                    if (ds != null) {
                        var d = LocalDate.parse(ds);
                        best = best == null ? d : reducer.apply(best, d);
                    }
                } catch (Exception ignored) {}
            }
            return best != null ? Optional.of(best) : Optional.empty();
        });
        return r != null ? r : Optional.empty();
    }

    /**
     * 最近一次写入（抓取）时间 — 用于持久缓存新鲜度判断。
     * 优先读行内 {@code ts} 字段（新格式）；旧行缺 ts 时回退到文件 mtime。
     */
    public Optional<Instant> latestTs(String code) {
        Optional<Instant> r = readSerialized(() -> {
            Path f = effectiveFile(code);
            List<String> lines = dataLines(f);
            if (lines == null) return Optional.<Instant>empty();
            if (!lines.isEmpty()) {
                String last = lines.get(lines.size() - 1);
                try {
                    JsonObject obj = JsonUtils.parseObject(last);
                    String ts = obj.getString("ts");
                    if (ts != null && !ts.isBlank()) {
                        var parsed = DataUtils.toInstant(ts);
                        if (parsed.isPresent()) return parsed;
                    }
                } catch (Exception ignored) {}
            }
            try {
                return Optional.of(Files.getLastModifiedTime(f).toInstant());
            } catch (IOException e) {
                return Optional.empty();
            }
        });
        return r != null ? r : Optional.empty();
    }

    private static String bucket(String code) {
        return String.format("%02x", (code.hashCode() & 0x7fffffff) % 256);
    }
}