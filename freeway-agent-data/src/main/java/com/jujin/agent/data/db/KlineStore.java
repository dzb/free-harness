package com.jujin.agent.data.db;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.freeway.ioc.annotation.Named;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Fixed-record binary K-line storage — one file per stock.
 *
 * Record format (44 bytes):
 *   int32  date (epoch days)  + float64 open/high/low/close + int64 volume
 *
 * No external dependencies — pure Java NIO.
 * Replaces the H2-based KLineRepository.
 */
public final class KlineStore {

    private static final Logger LOG = LoggerFactory.getLogger(KlineStore.class);
    private static final int RECORD_SIZE = 4 + 8 + 8 + 8 + 8 + 8; // 44 bytes

    private final Path baseDir;

    public KlineStore(@Named("appDir") Path baseDir) {
        this.baseDir = baseDir.resolve("market/kline");
    }

    /** Simple K-line bar record used for I/O. */
    public record Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                      BigDecimal close, long volume) implements KLineBar {
    }

    // ── Read ────────────────────────────────────────────

    /** Query bars in date range (default CN market). */
    public List<KLineBar> query(String code, LocalDate from, LocalDate to) {
        return query(code, Market.CN, from, to);
    }

    /** Query bars in date range. Returns empty list if file doesn't exist. */
    public List<KLineBar> query(String code, Market market, LocalDate from, LocalDate to) {
        Path file = filePath(code, market);
        if (!Files.exists(file)) return List.of();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int n = (int) (size / RECORD_SIZE);
            if (n == 0) return List.of();
            var buf = ch.map(FileChannel.MapMode.READ_ONLY, 0, size);
            // Binary search for start date
            int start = binarySearch(buf, n, (int) from.toEpochDay());
            if (start < 0) start = -(start + 1);
            if (start >= n) return List.of();
            List<KLineBar> result = new ArrayList<>();
            for (int i = start; i < n; i++) {
                int offset = i * RECORD_SIZE;
                LocalDate d = LocalDate.ofEpochDay(buf.getInt(offset));
                if (d.isAfter(to)) break;
                result.add(new Bar(d,
                    BigDecimal.valueOf(buf.getDouble(offset + 4)),
                    BigDecimal.valueOf(buf.getDouble(offset + 12)),
                    BigDecimal.valueOf(buf.getDouble(offset + 20)),
                    BigDecimal.valueOf(buf.getDouble(offset + 28)),
                    buf.getLong(offset + 36)));
            }
            return List.copyOf(result);
        } catch (IOException e) {
            LOG.warn("Failed to read kline for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    public Optional<LocalDate> latestDate(String code) { return latestDate(code, Market.CN); }

    public Optional<LocalDate> latestDate(String code, Market market) {
        Path file = filePath(code, market);
        if (!Files.exists(file)) return Optional.empty();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int n = (int) (size / RECORD_SIZE);
            if (n == 0) return Optional.empty();
            var buf = ch.map(FileChannel.MapMode.READ_ONLY, 0, size);
            int lastOffset = (n - 1) * RECORD_SIZE;
            return Optional.of(LocalDate.ofEpochDay(buf.getInt(lastOffset)));
        } catch (IOException e) { return Optional.empty(); }
    }

    public long count(String code) { return count(code, Market.CN); }

    public long count(String code, Market market) {
        Path file = filePath(code, market);
        if (!Files.exists(file)) return 0;
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            return ch.size() / RECORD_SIZE;
        } catch (IOException e) { return 0; }
    }

    // ── Write ───────────────────────────────────────────

    /** Upsert bars (default CN market). */
    public int upsert(List<? extends KLineBar> bars, String code) {
        return upsert(bars, code, Market.CN);
    }

    /** Upsert bars: merge with existing, deduplicate by date, write sorted. */
    public int upsert(List<? extends KLineBar> bars, String code, Market market) {
        if (bars.isEmpty()) return 0;
        // Read existing
        var existing = new TreeMap<LocalDate, KLineBar>();
        Path file = filePath(code, market);
        if (Files.exists(file)) {
            for (var b : query(code, market, LocalDate.ofEpochDay(0), LocalDate.now().plusDays(1)))
                existing.put(b.date(), b);
        }
        // Merge new
        for (var b : bars) existing.put(b.date(), b);
        // Write sorted
        try {
            Files.createDirectories(file.getParent());
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                var buf = ByteBuffer.allocate(existing.size() * RECORD_SIZE);
                for (var b : existing.values()) {
                    buf.putInt((int) b.date().toEpochDay());
                    buf.putDouble(b.open().doubleValue());
                    buf.putDouble(b.high().doubleValue());
                    buf.putDouble(b.low().doubleValue());
                    buf.putDouble(b.close().doubleValue());
                    buf.putLong(b.volume());
                }
                buf.flip();
                ch.write(buf);
            }
            return existing.size();
        } catch (IOException e) {
            LOG.error("Failed to write kline for {}: {}", code, e.getMessage());
            return 0;
        }
    }

    // ── Internal ────────────────────────────────────────

    private Path filePath(String code, Market market) {
        return baseDir.resolve(market.name()).resolve(code + ".bin");
    }

    /** Binary search in memory-mapped buffer for date >= target. */
    private static int binarySearch(ByteBuffer buf, int n, int targetDays) {
        int lo = 0, hi = n - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int midDays = buf.getInt(mid * RECORD_SIZE);
            if (midDays < targetDays) lo = mid + 1;
            else if (midDays > targetDays) hi = mid - 1;
            else return mid;
        }
        return -(lo + 1); // insertion point
    }
}
