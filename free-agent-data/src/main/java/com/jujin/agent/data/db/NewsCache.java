package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.client.NewsClient;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Date-keyed news cache for point-in-time backtest replay.
 * Files: {@code ~/.free-agent/market/news/{bucket}/{code}.jsonl} — 按 code 哈希分 256 桶。
 * Each line: {"date":"2026-06-25","ts":"...","title":"...","text":"..."}
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class NewsCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(NewsCache.class);

    private final Path dir;

    /** 每代码新闻缓存行数上限 — 约 2 周滚动窗口（单次抓取 50 条 × 数次诊断）。 */
    private static final int MAX_NEWS_LINES = 200;

    @com.jujin.freeway.ioc.annotation.Inject
    public NewsCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/news");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** Append articles for a stock. 滚动保留最新 {@value #MAX_NEWS_LINES} 行（快照语义上限）。 */
    public void append(String code, List<NewsClient.NewsArticle> articles, LocalDate fetchDate) {
        if (articles.isEmpty()) return;

        // 一次性迁移旧平面文件（回测历史数据）→ 分片桶；与读写同线程串行，保证不回填时也能被读到
        migrateLegacyOnce(code);

        var newLines = new ArrayList<String>();
        String ts = Instant.now().toString();
        for (var a : articles) {
            if (a.date() == null) continue;
            newLines.add("{\"date\":\"" + escape(a.date().toString())
                + "\",\"ts\":\"" + ts
                + "\",\"title\":\"" + escape(a.title())
                + "\",\"text\":\"" + escape(a.summary())
                + "\"}");
        }
        if (!newLines.isEmpty()) {
            appendRollingAsync(file(code), newLines, MAX_NEWS_LINES);
        }
    }

    /**
     * 旧版单目录布局 {@code market/news/{code}.jsonl} → 分片 {@code market/news/{bucket}/{code}.jsonl}。
     * 回测点时间重放依赖历史新闻，必须在首次分片写入时把旧文件搬进桶里，避免历史数据丢失。
     * 幂等：旧文件已不存在或桶文件已存在则跳过。
     */
    private void migrateLegacyOnce(String code) {
        runSerialized(() -> {
            Path legacy = legacyFile(code);
            Path sharded = file(code);
            if (!Files.exists(legacy) || Files.exists(sharded)) return;
            try {
                Files.createDirectories(sharded.getParent());
                Files.move(legacy, sharded);
                LOG.info("NewsCache migrated {} → {}", legacy.getFileName(), sharded.getParent().getFileName() + "/" + sharded.getFileName());
            } catch (IOException e) {
                LOG.warn("NewsCache legacy migration failed for {}: {}", code, e.getMessage());
            }
        });
    }

    /** Query news as-of a specific date (articles published on or before date). */
    public List<String> query(String code, LocalDate asOf) {
        List<String> results = readSerialized(() -> queryUnsafe(code, asOf));
        return results != null ? results : List.of();
    }

    private List<String> queryUnsafe(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        Path f = effectiveFile(code);
        if (!Files.exists(f)) return results;
        try (var lines = Files.lines(f)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("date");
                    if (ds != null && !LocalDate.parse(ds).isAfter(asOf))
                        results.add(obj.getString("title") + " — " + obj.getString("text"));
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("NewsCache query failed for {}: {}", code, e.getMessage());
        }
        return results;
    }

    /** Earliest article date. Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        Optional<LocalDate> r = readSerialized(() -> earliestDateUnsafe(code));
        return r != null ? r : Optional.empty();
    }

    private Optional<LocalDate> earliestDateUnsafe(String code) {
        Path f = effectiveFile(code);
        if (!Files.exists(f)) return Optional.empty();
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
                if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("date");
                if (ds != null) return Optional.of(LocalDate.parse(ds));
            }
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    /** Latest article date for freshness detection. Empty if no cache file. */
    public Optional<LocalDate> latestDate(String code) {
        Optional<LocalDate> r = readSerialized(() -> latestDateUnsafe(code));
        return r != null ? r : Optional.empty();
    }

    private Optional<LocalDate> latestDateUnsafe(String code) {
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
                String ds = obj.getString("date");
                if (ds != null) return Optional.of(LocalDate.parse(ds));
            }
        } catch (Exception ignored) {}
        return Optional.empty();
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
     * 分片文件路径 — 按 code 哈希分 256 个桶目录，避免全市场数千个文件堆在同一目录
     * （目录扫描慢、文件系统压力大）。桶号由 {@link String#hashCode()} 派生，跨 JVM 稳定。
     */
    private Path file(String code) {
        return dir.resolve(bucket(code)).resolve(code + ".jsonl");
    }

    /** 旧版单目录布局路径 — 兼容回测历史数据（未迁移前读取回退用）。 */
    private Path legacyFile(String code) {
        return dir.resolve(code + ".jsonl");
    }

    /** 读路径：优先分片文件，缺失时回退旧平面文件（历史回测数据）。须在串行化 executor 内调用。 */
    private Path effectiveFile(String code) {
        Path sharded = file(code);
        return Files.exists(sharded) ? sharded : legacyFile(code);
    }

    private static String bucket(String code) {
        return String.format("%02x", (code.hashCode() & 0x7fffffff) % 256);
    }

    private static String escape(String s) { return DataUtils.escapeJson(s); }
}
