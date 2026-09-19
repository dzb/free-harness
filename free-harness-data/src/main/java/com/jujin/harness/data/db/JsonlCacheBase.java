package com.jujin.harness.data.db;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Base class for JSONL caches with serialized write access.
 *
 * <p>Each cache instance holds a single-thread executor to serialize
 * all write operations, preventing concurrent writes from interleaving lines.
 * All writes go through {@link FileChannel} and are {@code force(true)}-flushed —
 * 进程崩溃不丢已提交的尾部数据。
 *
 * <p>Subclasses should call {@link #appendAsync(Path, String)} /
 * {@link #appendRollingAsync(Path, List, int)} instead of directly writing to files.
 */
public abstract class JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(JsonlCacheBase.class);

    /** Schema header 前缀 — 数据行格式标识，首行保留，永不参与滚动淘汰。 */
    protected static final String SCHEMA_HEADER_PREFIX = "{\"__schema\"";

    private final ExecutorService writeExecutor = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, getClass().getSimpleName() + "-writer");
        t.setDaemon(true);  // Don't block JVM shutdown
        return t;
    });

    // ═══════════════════════════════════════════════════════════════
    // Schema 版本标识
    // ═══════════════════════════════════════════════════════════════

    /** 缓存标识 — 用于 schema header（如 {@code {"__schema":"news.v1"}}）。 */
    protected abstract String cacheId();

    /**
     * 数据行格式/结构版本。变更行内字段语义（改名/改日期格式等）时必须递增；
     * 版本不匹配的文件视为过期缓存，读取返回空、下次写入整体重建（缓存可重抓，无需迁移）。
     *
     * <p>版本 1 特例：无 header 的存量文件视为 v1 数据（兼容读取），首次写入自动补 header。
     */
    protected int schemaVersion() { return 1; }

    /** 当前 schema header 行。 */
    protected final String schemaHeader() {
        return "{\"__schema\":\"" + cacheId() + ".v" + schemaVersion() + "\"}";
    }

    /**
     * 校验并确保文件带当前 schema header，返回数据行（不含 header）。
     *
     * <p>规则（须在串行化写入线程内调用）：
     * <ul>
     *   <li>文件不存在 → 写入 header 新建</li>
     *   <li>无 header 存量文件（旧格式 v1）→ 兼容，补写 header 保留数据</li>
     *   <li>header 与当前版本不一致 → 缓存作废，数据清空重建（不可混读）</li>
     * </ul>
     */
    protected List<String> ensureSchemaHeader(Path file) throws IOException {
        var data = new ArrayList<String>();
        String header = null;
        if (Files.exists(file)) {
            for (String l : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String s = l.strip();
                if (s.isBlank()) continue;
                if (header == null && s.startsWith(SCHEMA_HEADER_PREFIX)) header = s;
                else data.add(s);
            }
        }
        if (header == null) {
            if (schemaVersion() > 1) {
                // 新版本读取无 header 存量（= v1 数据）→ 视为不兼容
                LOG.warn("{} schema v1 存量文件 {} 与 v{} 不兼容 — 缓存作废重建",
                    cacheId(), file.getFileName(), schemaVersion());
                data.clear();
            }
            header = schemaHeader();
        } else if (!header.equals(schemaHeader())) {
            LOG.warn("{} schema {} → {}: {} 缓存作废重建（读取将视为无数据）",
                cacheId(), header, schemaHeader(), file.getFileName());
            data.clear();
        }
        writeWithHeader(file, data);
        return data;
    }

    /** 原子整体重写：header + 数据行（header 恒为首行）。 */
    protected final void writeWithHeader(Path file, List<String> dataLines) throws IOException {
        var lines = new ArrayList<String>(dataLines.size() + 1);
        lines.add(schemaHeader());
        lines.addAll(dataLines);
        writeAtomic(file, lines);
    }

    /**
     * Append content to a file asynchronously in a serialized manner.
     * All writes to the same cache instance are queued and executed sequentially.
     * 写后立即 force 刷盘（S8：进程崩溃不丢尾部）。
     *
     * @param file the target JSONL file
     * @param content the content to append (should include trailing newline)
     */
    protected void appendAsync(Path file, String content) {
        if (content == null || content.isBlank()) return;

        submitWrite(() -> {
            try {
                ensureParent(file);
                var data = ensureSchemaHeader(file);
                data.add(content.strip());
                writeWithHeader(file, data);
            } catch (IOException e) {
                LOG.warn("{} append failed for {}: {}",
                    getClass().getSimpleName(), file.getFileName(), e.getMessage());
            }
        });
    }

    /**
     * 滚动追加 — 快照语义的 JSONL 缓存上限约束：合并现有行与新行，
     * 每文件只保留最新 {@code maxLines} 行（原子重写 + 刷盘）。
     * 读-改-写整体在写入线程内串行执行，避免并发 append 竞态。
     *
     * @param file     the target JSONL file
     * @param newLines 新行（不含换行符）
     * @param maxLines 每文件保留的最大行数
     */
    protected void appendRollingAsync(Path file, List<String> newLines, int maxLines) {
        if (newLines == null || newLines.isEmpty()) return;

        submitWrite(() -> {
            try {
                ensureParent(file);
                var data = ensureSchemaHeader(file);
                for (String line : newLines) {
                    String l = line.strip();
                    if (!l.isBlank()) data.add(l);
                }
                int from = Math.max(0, data.size() - maxLines);
                // 原子替换：写临时文件 + force + rename，崩溃/断电不会落在截断间隙丢整文件
                writeWithHeader(file, data.subList(from, data.size()));
            } catch (IOException e) {
                LOG.warn("{} rolling append failed for {}: {}",
                    getClass().getSimpleName(), file.getFileName(), e.getMessage());
                try {
                    Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".tmp"));
                } catch (IOException ignored) {}
            }
        });
    }

    /**
     * 按日期键去重追加 — 同日旧行被替换（upsert 语义），文件行数 = 不同日期数，
     * 防重复写入导致文件无界增长。整体走「读-改-写 + 临时文件 + rename」原子替换。
     *
     * @param file     the target JSONL file
     * @param dateKey  日期键（ISO 格式，须与行内 {@code "date":"<date>"} 严格一致）
     * @param line     新行（不含换行符）
     */
    protected void upsertByDateAsync(Path file, String dateKey, String line) {
        upsertByDateAsync(file, dateKey, line, 0);
    }

    /**
     * @param maxDates 保留的日期行数上限（0 = 无界，兼容旧行为）。行数 = 历史天数、
     *                 永不淘汰会让每次日更都重写整文件 — 写放大随年限线性恶化（审计 F-14）。
     */
    protected void upsertByDateAsync(Path file, String dateKey, String line, int maxDates) {
        if (line == null || line.isBlank()) return;
        String key = "\"date\":\"" + dateKey + "\"";
        submitWrite(() -> {
            try {
                ensureParent(file);
                var data = ensureSchemaHeader(file);
                data.removeIf(s -> s.contains(key)); // 同日旧快照被替换
                data.add(line.strip());
                if (maxDates > 0 && data.size() > maxDates) {
                    data = new java.util.ArrayList<>(data.subList(data.size() - maxDates, data.size()));
                }
                writeWithHeader(file, data);
            } catch (IOException e) {
                LOG.warn("{} upsert-by-date failed for {}: {}",
                    getClass().getSimpleName(), file.getFileName(), e.getMessage());
            }
        });
    }

    /**
     * 精确行去重追加 — 已存在的行（内容完全相同）不重复写入，
     * 幂等重放（重复回填/重复诊断）不产生重复行。串行执行，尾部 force 刷盘。
     *
     * @param file     the target JSONL file
     * @param newLines 新行（不含换行符）
     */
    protected void dedupAppendAsync(Path file, List<String> newLines) {
        if (newLines == null || newLines.isEmpty()) return;
        submitWrite(() -> {
            try {
                ensureParent(file);
                var existing = new java.util.HashSet<String>(ensureSchemaHeader(file));
                var pending = new StringBuilder();
                for (String l : newLines) {
                    String s = l.strip();
                    if (!s.isBlank() && existing.add(s)) {
                        pending.append(s).append('\n');
                    }
                }
                if (pending.length() == 0) return;
                try (var ch = FileChannel.open(file,
                        StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                    ch.write(StandardCharsets.UTF_8.encode(pending.toString()));
                    ch.force(true);
                }
            } catch (IOException e) {
                LOG.warn("{} dedup append failed for {}: {}",
                    getClass().getSimpleName(), file.getFileName(), e.getMessage());
            }
        });
    }

    /**
     * 去重追加 + 行数封顶（滚动淘汰最旧行）。语义同 {@link #dedupAppendAsync}，
     * 但文件总行数恒 ≤ maxLines（审计 F-14：Announcements/Consensus 无界增长）。
     * 代价：每次写为整文件原子重写 — 尺寸有界后恒定廉价。
     */
    protected void dedupAppendRollingAsync(Path file, List<String> newLines, int maxLines) {
        if (newLines == null || newLines.isEmpty()) return;
        submitWrite(() -> {
            try {
                ensureParent(file);
                var seen = new java.util.HashSet<String>();
                var merged = new java.util.ArrayList<String>();
                for (String l : ensureSchemaHeader(file)) {
                    String s = l.strip();
                    if (!s.isBlank() && seen.add(s)) merged.add(s);
                }
                for (String l : newLines) {
                    String s = l.strip();
                    if (!s.isBlank() && seen.add(s)) merged.add(s);
                }
                if (merged.size() > maxLines) {
                    merged = new java.util.ArrayList<>(
                        merged.subList(merged.size() - maxLines, merged.size()));
                }
                writeWithHeader(file, merged);
            } catch (IOException e) {
                LOG.warn("{} dedup-rolling append failed for {}: {}",
                    getClass().getSimpleName(), file.getFileName(), e.getMessage());
            }
        });
    }

    /**
     * 原子整体重写：临时文件 + force + rename（崩溃/断电不丢整文件）。
     */
    private static void writeAtomic(Path file, List<String> lines) throws IOException {
        String content = String.join("\n", lines) + "\n";
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (var ch = FileChannel.open(tmp,
                StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            ch.write(StandardCharsets.UTF_8.encode(content));
            ch.force(true);
        }
        try {
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 确保目标文件父目录存在（分片缓存桶目录首次写入时创建）。 */
    private static void ensureParent(Path file) throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
    }

    /**
     * 提交写任务 — executor 已关闭（停机窗口）时静默丢弃并记日志，
     * 避免向调用方冒泡未捕获的 {@code RejectedExecutionException}。
     */
    private void submitWrite(Runnable task) {
        try {
            writeExecutor.submit(task);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            LOG.debug("{} write rejected — executor shut down", getClass().getSimpleName());
        }
    }

    /**
     * 在串行化写入线程内执行读操作。
     *
     * <p>整体重写（read-modify-write + rename）与追加写并发时，
     * 把读也提交到同一单线程 executor，读写完全串行，杜绝撕裂读。
     * executor 关闭后返回 null（调用方应视为空数据）。
     */
    protected <T> T readSerialized(Supplier<T> read) {
        Future<T> future;
        try {
            future = writeExecutor.submit(() -> read.get());
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return null; // 已关闭 — 视为空数据
        }
        try {
            return future.get(90, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            // 审计 F-13：一个卡死的 fsync 曾能永久挂起读链（诊断经此取数）。
            // 写路径全部是原子 rename/append，读者直读文件恒见一致内容 — 超时后直接读兜底。
            future.cancel(true);
            LOG.warn("{} serialized read timed out — direct read fallback", getClass().getSimpleName());
            try {
                return read.get();
            } catch (Exception e) {
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            LOG.warn("{} serialized read failed: {}", getClass().getSimpleName(), e.getMessage());
            return null;
        }
    }

    /** 在串行化写入线程内执行一次性迁移等写操作，阻塞等待完成。 */
    protected void runSerialized(Runnable action) {
        Future<?> future;
        try {
            future = writeExecutor.submit(action);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return; // 已关闭 — 忽略
        }
        try {
            future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warn("{} serialized task failed: {}", getClass().getSimpleName(), e.getMessage());
        }
    }

    /**
     * Shutdown the write executor and wait for pending writes to complete.
     * Call this during application shutdown.
     */
    public void close() {
        writeExecutor.shutdown();
        try {
            if (!writeExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("{} write executor did not terminate in time, forcing shutdown",
                    getClass().getSimpleName());
                writeExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            writeExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
