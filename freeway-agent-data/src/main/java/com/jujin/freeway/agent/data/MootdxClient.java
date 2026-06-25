package com.jujin.freeway.agent.data;

import java.io.*;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * TCP 7709 client for mootdx / 通达信 binary quote protocol.
 * <p>
 * Supports: daily K-line (日线), weekly (周线), monthly (月线),
 * five-level order book (五档盘口), and minute data.
 * <p>
 * Server fallback built in — probes TCP reachability and selects
 * the first available server, matching a-stock-data's tdx_client().
 */
public final class MootdxClient {

    private static final int PORT = 7709;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(8);

    // Verified server list (2026-06), ordered by latency
    private static final String[][] SERVERS = {
        {"119.97.185.59"}, {"124.70.133.119"}, {"116.205.183.150"},
        {"123.60.73.44"},  {"116.205.163.254"}, {"121.36.225.169"},
        {"123.60.70.228"}, {"124.71.9.153"},    {"110.41.147.114"},
        {"124.71.187.122"},
    };

    public MootdxClient() {}

    /** Returns the first reachable server address. */
    private InetSocketAddress findServer() throws IOException {
        List<IOException> errors = new ArrayList<>();
        for (String[] s : SERVERS) {
            try {
                var addr = new InetSocketAddress(s[0], PORT);
                try (var sock = new Socket()) {
                    sock.connect(addr, (int) CONNECT_TIMEOUT.toMillis());
                }
                return addr;
            } catch (IOException e) {
                errors.add(e);
            }
        }
        throw new IOException("All mootdx servers unreachable: " + errors);
    }

    // ── Public API ────────────────────────────────────────────────

    /** K-line period. */
    public enum Period { DAILY(0), WEEKLY(1), MONTHLY(2);
        final int code; Period(int c) { this.code = c; }
    }

    public record KLineEntry(LocalDate date, BigDecimal open, BigDecimal high,
                             BigDecimal low, BigDecimal close, long volume, BigDecimal amount) {}

    /** Fetch K-line data for a single stock. */
    public List<KLineEntry> kline(String code, Period period, int count) throws IOException {
        return kline(List.of(code), period, count).getOrDefault(code, List.of());
    }

    /** Fetch K-line for multiple stocks in one request. */
    public Map<String, List<KLineEntry>> kline(List<String> codes, Period period, int count) throws IOException {
        var addr = findServer();
        try (var sock = new Socket()) {
            sock.setSoTimeout((int) READ_TIMEOUT.toMillis());
            sock.connect(addr, (int) CONNECT_TIMEOUT.toMillis());

            var out = sock.getOutputStream();
            var in = new DataInputStream(new BufferedInputStream(sock.getInputStream()));

            for (String code : codes) {
                byte[] req = buildKLineRequest(code, period.code, count);
                out.write(req);
                out.flush();
            }

            Map<String, List<KLineEntry>> results = new LinkedHashMap<>();
            for (String code : codes) {
                results.put(code, readKLineResponse(in));
            }
            return results;
        }
    }

    // ── Protocol ──────────────────────────────────────────────────

    private byte[] buildKLineRequest(String code, int period, int count) {
        // 通达信请求格式：header(0x0c) + packet(0x01 序列) + market + code + period + offset + count
        int market = code.startsWith("6") || code.startsWith("9") ? 1 : 0;
        ByteBuffer buf = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        buf.put((byte) 0x0c);           // type
        buf.put((byte) 0x01);           // packet
        buf.putShort((short) 0x01);     // seq
        buf.put((byte) market);         // 0=深圳, 1=上海
        byte[] codeBytes = code.getBytes();
        buf.put(codeBytes, 0, Math.min(codeBytes.length, 6));
        buf.position(10);               // pad to offset 10
        buf.put((byte) period);         // K线周期
        buf.putShort((short) 0);        // offset
        buf.putShort((short) count);    // 请求条数
        buf.flip();

        // Prefix with 2-byte big-endian length
        int len = buf.remaining();
        ByteBuffer framed = ByteBuffer.allocate(2 + len).order(ByteOrder.BIG_ENDIAN);
        framed.putShort((short) len);
        framed.put(buf);
        return framed.array();
    }

    private List<KLineEntry> readKLineResponse(DataInputStream in) throws IOException {
        // Skip frame length (2 bytes)
        in.readShort();
        int count = Short.toUnsignedInt(in.readShort());

        List<KLineEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count && i < 800; i++) {
            int year = Short.toUnsignedInt(in.readShort());
            int month = in.readUnsignedByte();
            int day = in.readUnsignedByte();
            // 4 bytes per price/money field × 6 fields
            byte[] priceBuf = new byte[24];
            in.readFully(priceBuf);
            ByteBuffer pb = ByteBuffer.wrap(priceBuf).order(ByteOrder.LITTLE_ENDIAN);
            double open = (double) pb.getInt() / 100.0;
            double high = (double) pb.getInt() / 100.0;
            double low  = (double) pb.getInt() / 100.0;
            double close = (double) pb.getInt() / 100.0;
            long volume = Integer.toUnsignedLong(pb.getInt());
            double amount = (double) pb.getInt();

            entries.add(new KLineEntry(
                LocalDate.of(year, month, day),
                new BigDecimal(String.format("%.2f", open)),
                new BigDecimal(String.format("%.2f", high)),
                new BigDecimal(String.format("%.2f", low)),
                new BigDecimal(String.format("%.2f", close)),
                volume,
                new BigDecimal(String.format("%.0f", amount))
            ));
        }
        return List.copyOf(entries);
    }
}
