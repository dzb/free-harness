package com.jujin.agent.data.db;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.freeway.ioc.annotation.Inject;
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
 * <h3>Format V2 (current, 56 bytes/record)</h3>
 * <pre>
 * Offset  Size   Type    Field
 * 0       4      int32   trade_date (epoch days since 1970-01-01)
 * 4       8      float64 open
 * 12      8      float64 high
 * 20      8      float64 low
 * 28      8      float64 close
 * 36      8      int64   volume
 * 44      8      float64 amount (成交额, 元)
 * 52      4      float32 _reserved
 * </pre>
 *
 * <h3>Format V1 (legacy, 44 bytes/record — migrated on first read)</h3>
 * Same layout without amount and reserved fields.
 *
 * <h3>Period suffix convention</h3>
 * <ul>
 *   <li>Daily:   {@code 600519.bin}</li>
 *   <li>Weekly:  {@code 600519_W.bin}</li>
 *   <li>Monthly: {@code 600519_M.bin}</li>
 * </ul>
 *
 * <p>No external dependencies — pure Java NIO.
 * Replaces the H2-based KLineRepository.
 */
public final class KlineStore {

    private static final Logger LOG = LoggerFactory.getLogger(KlineStore.class);

    /** Legacy format size (44 bytes) — OHLCV only, no amount. */
    private static final int RECORD_SIZE_V1 = 44;
    /** Current format size (56 bytes) — OHLCV + amount + reserved. */
    public static final int RECORD_SIZE = 56;

    /** K-line period, used as filename suffix. */
    public enum Period {
        DAILY(""),
        WEEKLY("_W"),
        MONTHLY("_M");

        final String suffix;
        Period(String s) { suffix = s; }
    }

    private final Path baseDir;

    public KlineStore(@Inject("appDir") Path baseDir) {
        this.baseDir = baseDir.resolve("market/kline");
    }

    /** Simple K-line bar record used for I/O. Includes amount. */
    public record Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                      BigDecimal close, long volume, BigDecimal amount) implements KLineBar {
        public Bar {
            if (amount == null) amount = BigDecimal.ZERO;
        }
    }

    // ── Read ────────────────────────────────────────────

    /** Query daily bars in date range (default CN market). */
    public List<KLineBar> query(String code, LocalDate from, LocalDate to) {
        return query(code, Market.CN, Period.DAILY, from, to);
    }

    /** Query daily bars in date range (default period = DAILY). */
    public List<KLineBar> query(String code, Market market, LocalDate from, LocalDate to) {
        return query(code, market, Period.DAILY, from, to);
    }

    /** Query bars in date range for a given period. Returns empty list if file doesn't exist. */
    public List<KLineBar> query(String code, Market market, Period period,
                                LocalDate from, LocalDate to) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return List.of();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size == 0) return List.of();

            int recordSize = detectRecordSize(size);
            if (recordSize == 0) {
                LOG.warn("Unrecognized K-line file format: {} (size={})", file, size);
                return List.of();
            }

            int n = (int) (size / recordSize);
            // Read into heap — avoid MappedByteBuffer (Windows locks mapped files)
            var buf = ByteBuffer.allocate((int) size);
            ch.read(buf);
            buf.flip();
            boolean isV1 = recordSize == RECORD_SIZE_V1;

            // Binary search for start date
            int start = binarySearch(buf, n, recordSize, (int) from.toEpochDay());
            if (start < 0) start = -(start + 1);
            if (start >= n) return List.of();

            List<KLineBar> result = new ArrayList<>();
            for (int i = start; i < n; i++) {
                int offset = i * recordSize;
                LocalDate d = LocalDate.ofEpochDay(buf.getInt(offset));
                if (d.isAfter(to)) break;
                BigDecimal amount;
                if (isV1) {
                    amount = BigDecimal.ZERO;
                } else {
                    amount = BigDecimal.valueOf(buf.getDouble(offset + 44));
                }
                result.add(new Bar(d,
                    BigDecimal.valueOf(buf.getDouble(offset + 4)),
                    BigDecimal.valueOf(buf.getDouble(offset + 12)),
                    BigDecimal.valueOf(buf.getDouble(offset + 20)),
                    BigDecimal.valueOf(buf.getDouble(offset + 28)),
                    buf.getLong(offset + 36),
                    amount));
            }
            return List.copyOf(result);
        } catch (IOException e) {
            LOG.warn("Failed to read kline for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    /** Get latest date for a stock (default period = DAILY). */
    public Optional<LocalDate> latestDate(String code) { return latestDate(code, Market.CN); }

    public Optional<LocalDate> latestDate(String code, Market market) {
        return latestDate(code, market, Period.DAILY);
    }

    public Optional<LocalDate> latestDate(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return Optional.empty();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(size);
            if (rs == 0 || size == 0) return Optional.empty();
            int n = (int) (size / rs);
            var buf = ByteBuffer.allocate((int) size);
            ch.read(buf);
            buf.flip();
            int lastOffset = (n - 1) * rs;
            return Optional.of(LocalDate.ofEpochDay(buf.getInt(lastOffset)));
        } catch (IOException e) { return Optional.empty(); }
    }

    /** Count bars for a stock (default period = DAILY). */
    public long count(String code) { return count(code, Market.CN); }

    public long count(String code, Market market) {
        return count(code, market, Period.DAILY);
    }

    public long count(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return 0;
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(size);
            return rs == 0 ? 0 : size / rs;
        } catch (IOException e) { return 0; }
    }

    // ── Write ───────────────────────────────────────────

    /** Upsert daily bars (default CN market). */
    public int upsert(List<? extends KLineBar> bars, String code) {
        return upsert(bars, code, Market.CN, Period.DAILY);
    }

    /** Upsert daily bars. */
    public int upsert(List<? extends KLineBar> bars, String code, Market market) {
        return upsert(bars, code, market, Period.DAILY);
    }

    /**
     * Upsert bars: merge with existing, deduplicate by date, write sorted.
     * Always writes V2 (56-byte) format.
     */
    public int upsert(List<? extends KLineBar> bars, String code, Market market, Period period) {
        if (bars.isEmpty()) return 0;
        // Read existing
        var existing = new TreeMap<LocalDate, KLineBar>();
        Path file = filePath(code, market, period);
        if (Files.exists(file)) {
            for (var b : query(code, market, period,
                    LocalDate.ofEpochDay(0), LocalDate.now().plusDays(1)))
                existing.put(b.date(), b);
        }
        // Merge new
        for (var b : bars) existing.put(b.date(), b);
        // Write sorted in V2 format
        try {
            Files.createDirectories(file.getParent());
            try (var ch = FileChannel.open(file, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                var buf = ByteBuffer.allocate(existing.size() * RECORD_SIZE);
                for (var b : existing.values())
                    writeRecord(buf, b, true);
                buf.flip();
                ch.write(buf);
            }
            return existing.size();
        } catch (IOException e) {
            LOG.error("Failed to write kline for {}: {}", code, e.getMessage(), e);
            return 0;
        }
    }

    // ── Migration ───────────────────────────────────────

    /**
     * Migrate a single stock file from V1 (44 bytes) to V2 (56 bytes).
     * Called automatically on read when old format is detected.
     * Returns true if migration occurred.
     */
    public boolean migrate(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return false;
        try {
            long size = Files.size(file);
            if (size % RECORD_SIZE_V1 != 0 || size == 0) return false;
            // Read all V1 records
            var bars = new ArrayList<KLineBar>();
            try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
                int n = (int) (size / RECORD_SIZE_V1);
                var buf = ByteBuffer.allocate((int) size);
                ch.read(buf);
                buf.flip();
                bars = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    int offset = i * RECORD_SIZE_V1;
                    bars.add(new Bar(
                        LocalDate.ofEpochDay(buf.getInt(offset)),
                        BigDecimal.valueOf(buf.getDouble(offset + 4)),
                        BigDecimal.valueOf(buf.getDouble(offset + 12)),
                        BigDecimal.valueOf(buf.getDouble(offset + 20)),
                        BigDecimal.valueOf(buf.getDouble(offset + 28)),
                        buf.getLong(offset + 36),
                        BigDecimal.ZERO));
                }
                // Rewrite as V2
                try (var wch = FileChannel.open(file, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    var wbuf = ByteBuffer.allocate(n * RECORD_SIZE);
                    for (var b : bars)
                        writeRecord(wbuf, b, false); // V1 migration: amount unavailable
                    wbuf.flip();
                    wch.write(wbuf);
                }
            }
            LOG.info("Migrated {} to V2 format ({} records, {} bytes -> {} bytes)",
                file.getFileName(), bars.size(), size, bars.size() * RECORD_SIZE);
            return true;
        } catch (IOException e) {
            LOG.warn("Failed to migrate {}: {}", file.getFileName(), e.getMessage());
            return false;
        }
    }

    /** Migrate all V1 files in a market directory. Returns count of migrated files. */
    public int migrateAll(Market market) {
        Path dir = baseDir.resolve(market.name());
        if (!Files.exists(dir)) return 0;
        int count = 0;
        try (var files = Files.list(dir)) {
            for (var f : files.toList()) {
                if (!f.toString().endsWith(".bin")) continue;
                long sz = Files.size(f);
                if (sz > 0 && sz % RECORD_SIZE_V1 == 0 && sz % RECORD_SIZE != 0) {
                    String name = f.getFileName().toString().replace(".bin", "");
                    if (migrate(name, market, Period.DAILY)) count++;
                }
            }
        } catch (IOException e) {
            LOG.warn("Migration scan failed for {}: {}", market, e.getMessage());
        }
        return count;
    }

    // ── Internal ────────────────────────────────────────

    /** Resolve file path with period suffix. Period.DAILY → no suffix. */
    public Path filePath(String code, Market market, Period period) {
        return baseDir.resolve(market.name()).resolve(code + period.suffix + ".bin");
    }

    /** Detect record size from file size. Returns 0 if unrecognized. */
    private static int detectRecordSize(long fileSize) {
        if (fileSize % RECORD_SIZE == 0) return RECORD_SIZE;
        if (fileSize % RECORD_SIZE_V1 == 0) return RECORD_SIZE_V1;
        return 0;
    }

    /** Binary search in memory-mapped buffer for date >= target. */
    private static void writeRecord(ByteBuffer buf, KLineBar b, boolean includeAmount) {
        buf.putInt((int) b.date().toEpochDay());
        buf.putDouble(b.open().doubleValue());
        buf.putDouble(b.high().doubleValue());
        buf.putDouble(b.low().doubleValue());
        buf.putDouble(b.close().doubleValue());
        buf.putLong(b.volume());
        buf.putDouble(includeAmount ? b.amount().doubleValue() : 0.0);
        buf.putFloat(0f); // reserved
    }

    private static int binarySearch(ByteBuffer buf, int n, int recordSize, int targetDays) {
        int lo = 0, hi = n - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int midDays = buf.getInt(mid * recordSize);
            if (midDays < targetDays) lo = mid + 1;
            else if (midDays > targetDays) hi = mid - 1;
            else return mid;
        }
        return -(lo + 1); // insertion point
    }
}
