package com.jujin.agent.data.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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

    private final ExecutorService writeExecutor = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, getClass().getSimpleName() + "-writer");
        t.setDaemon(true);  // Don't block JVM shutdown
        return t;
    });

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

        writeExecutor.submit(() -> {
            try (var ch = FileChannel.open(file,
                    StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                ch.write(StandardCharsets.UTF_8.encode(content));
                ch.force(true);
            } catch (IOException e) {
                LOG.warn("{} append failed for {}: {}",
                    getClass().getSimpleName(), file.getFileName(), e.getMessage());
            }
        });
    }

    /**
     * 滚动追加 — 快照语义的 JSONL 缓存上限约束：合并现有行与新行，
     * 每文件只保留最新 {@code maxLines} 行（整体重写 + 刷盘）。
     * 读-改-写整体在写入线程内串行执行，避免并发 append 竞态。
     *
     * @param file     the target JSONL file
     * @param newLines 新行（不含换行符）
     * @param maxLines 每文件保留的最大行数
     */
    protected void appendRollingAsync(Path file, List<String> newLines, int maxLines) {
        if (newLines == null || newLines.isEmpty()) return;

        writeExecutor.submit(() -> {
            try {
                var all = new ArrayList<String>();
                if (Files.exists(file)) {
                    for (String line : Files.readAllLines(file)) {
                        line = line.strip();
                        if (!line.isBlank()) all.add(line);
                    }
                }
                for (String line : newLines) {
                    String l = line.strip();
                    if (!l.isBlank()) all.add(l);
                }
                int from = Math.max(0, all.size() - maxLines);
                String content = String.join("\n", all.subList(from, all.size())) + "\n";
                try (var ch = FileChannel.open(file,
                        StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    ch.write(StandardCharsets.UTF_8.encode(content));
                    ch.force(true);
                }
            } catch (IOException e) {
                LOG.warn("{} rolling append failed for {}: {}",
                    getClass().getSimpleName(), file.getFileName(), e.getMessage());
            }
        });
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
