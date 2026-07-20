package com.jujin.agent.data.db;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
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

    /** Query bars in date range for a given period. Returns empty list if file doesn't exist.
     *  <p>只读取日期范围内的记录，不做全文件读取。二分搜索定位于O(log n)。 */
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
            boolean isV1 = recordSize == RECORD_SIZE_V1;
            int fromDays = (int) from.toEpochDay();
            int toDays = (int) to.toEpochDay();

            // 二分搜索起始记录（只读 4 字节日期）
            int start = binarySearchFile(ch, n, recordSize, fromDays);
            if (start < 0) start = -(start + 1);
            if (start >= n) return List.of();

            // 二分搜索结束记录（exclusive）
            int end = binarySearchFile(ch, n, recordSize, toDays + 1);
            if (end < 0) end = -(end + 1);
            if (start >= end) return List.of();

            // 只读取需要的字节范围
            int count = end - start;
            var buf = ByteBuffer.allocate(count * recordSize);
            ch.read(buf, (long) start * recordSize);
            buf.flip();

            List<KLineBar> result = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int offset = i * recordSize;
                LocalDate d = LocalDate.ofEpochDay(buf.getInt(offset));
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
    /** 获取最新 K 线日期（默认日线）。 */
    public Optional<LocalDate> latestDate(StockIdentity stock) {
        return latestDate(stock.code(), stock.market(), Period.DAILY);
    }

    /** 获取最新 K 线日期。只读取文件尾部 4 字节。 */
    public Optional<LocalDate> latestDate(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return Optional.empty();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(size);
            if (rs == 0 || size == 0) return Optional.empty();
            int n = (int) (size / rs);
            var dateBuf = ByteBuffer.allocate(4);
            ch.read(dateBuf, (long) (n - 1) * rs);
            dateBuf.flip();
            return Optional.of(LocalDate.ofEpochDay(dateBuf.getInt()));
        } catch (IOException e) { return Optional.empty(); }
    }

    /** 获取某股票 K 线记录数（仅读文件大小，不加载数据）。 */
    public int recordCount(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return 0;
        try {
            long size = Files.size(file);
            int rs = detectRecordSize(size);
            if (rs == 0) return 0;
            return (int) (size / rs);
        } catch (IOException e) { return 0; }
    }

    /** Get earliest date for a stock (default period = DAILY). */
    public Optional<LocalDate> earliestDate(String code, Market market, Period period) {
        Path file = filePath(code, market, period);
        if (!Files.exists(file)) return Optional.empty();
        try (var ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            int rs = detectRecordSize(size);
            if (rs == 0 || size == 0) return Optional.empty();
            var buf = ByteBuffer.allocate(rs);
            ch.read(buf);
            buf.flip();
            return Optional.of(LocalDate.ofEpochDay(buf.getInt(0)));
        } catch (IOException e) { return Optional.empty(); }
    }

    /** Count bars for a stock (default period = DAILY). */
    public long count(StockIdentity stock) {
        return count(stock.code(), stock.market(), Period.DAILY);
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

    /**
     * 文件内二分搜索：在已打开的 FileChannel 上随机读取 4 字节日期做搜索。
     * 只读取 log₂(n) 次 × 4 字节，不加载全文件。
     */
    private static int binarySearchFile(FileChannel ch, int n, int recordSize, int targetDays) throws IOException {
        int lo = 0, hi = n - 1;
        var dateBuf = ByteBuffer.allocate(4);
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            dateBuf.clear();
            ch.read(dateBuf, (long) mid * recordSize);
            dateBuf.flip();
            int midDays = dateBuf.getInt();
            if (midDays < targetDays) lo = mid + 1;
            else if (midDays > targetDays) hi = mid - 1;
            else return mid;
        }
        return -(lo + 1);
    }

    /** Buffer 内二分搜索（保留用于 upsert 中的全量读取场景）。 */
    private static int binarySearch(ByteBuffer buf, int n, int recordSize, int targetDays) {
        int lo = 0, hi = n - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int midDays = buf.getInt(mid * recordSize);
            if (midDays < targetDays) lo = mid + 1;
            else if (midDays > targetDays) hi = mid - 1;
            else return mid;
        }
        return -(lo + 1);
    }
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

}
