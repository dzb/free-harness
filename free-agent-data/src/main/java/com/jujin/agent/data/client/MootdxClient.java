package com.jujin.agent.data.client;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.jujin.agent.data.client.MootdxRateLimiter;
import com.jujin.agent.data.KLineBar;

public final class MootdxClient {

    private static final Logger LOG = LoggerFactory.getLogger(MootdxClient.class);

    private static final int PORT = 7709;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);

    private static final String[][] SERVERS = {
        {"115.238.90.165"}, {"218.75.126.9"}, {"116.205.183.150"},
        {"123.60.73.44"},  {"116.205.163.254"}, {"121.36.225.169"},
        {"123.60.70.228"}, {"124.71.9.153"},    {"110.41.147.114"},
        {"124.71.187.122"},
    };

    private static final byte[] SETUP1 = hexToBytes("0c0218930001030003000d0001");
    private static final byte[] SETUP2 = hexToBytes("0c0218940001030003000d0002");
    private static final byte[] SETUP3 = hexToBytes(
        "0c031899000120002000db0fd5d0c9ccd6a4a8af0000008fc22540130000d500c9ccbdf0d7ea00000002");

    public enum Period {
        DAILY(9);
        final int code; Period(int c) { this.code = c; }
    }

    public record KLineEntry(LocalDate date, BigDecimal open, BigDecimal high,
                             BigDecimal low, BigDecimal close, long volume, BigDecimal amount)
                             implements KLineBar {}

    public List<KLineEntry> kline(String code, Period period, int count) throws IOException {
        return kline(List.of(code), period, count).getOrDefault(code, List.of());
    }

    /** TDX 单页最大根数（parseBars 上限 800）。 */
    private static final int MAX_PAGE = 800;

    /**
     * 分页拉取 K 线直到覆盖 {@code sinceDate}（含）。
     *
     * <p>TDX 协议支持 start 偏移：start 越大越旧。页面内正序（旧→新），
     * 逐页前推直到页内最早日期早于 sinceDate 或服务器返回空页。
     * 返回按日期升序去重后的完整序列，单次连接完成。
     */
    public List<KLineEntry> klineSince(String code, Period period, LocalDate sinceDate) throws IOException {
        MootdxRateLimiter.INSTANCE.acquire();
        var addr = findServer();
        try (var sock = new Socket()) {
            sock.setSoTimeout((int) READ_TIMEOUT.toMillis());
            sock.connect(addr, (int) CONNECT_TIMEOUT.toMillis());
            var out = sock.getOutputStream();
            var in = sock.getInputStream();

            out.write(SETUP1); out.flush(); drain(in);
            out.write(SETUP2); out.flush(); drain(in);
            out.write(SETUP3); out.flush(); drain(in);

            var byDate = new LinkedHashMap<LocalDate, KLineEntry>();
            for (int start = 0; start < 100_000; start += MAX_PAGE) {
                out.write(buildRequest(code, period.code, start, MAX_PAGE));
                out.flush();
                var page = readBars(in, period);
                if (page.isEmpty()) break;
                for (var b : page) byDate.putIfAbsent(b.date(), b);
                // 页内正序（旧→新），page.get(0) 为页内最早
                if (page.get(0).date().isBefore(sinceDate)) break;
                try { Thread.sleep(50); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during paginated fetch", e);
                }
            }
            var sorted = new ArrayList<>(byDate.values());
            sorted.sort(Comparator.comparing(KLineEntry::date));
            return List.copyOf(sorted);
        }
    }

    public Map<String, List<KLineEntry>> kline(List<String> codes, Period period, int count)
            throws IOException {
        MootdxRateLimiter.INSTANCE.acquire();
        var addr = findServer();
        Map<String, List<KLineEntry>> results = new LinkedHashMap<>();
        try (var sock = new Socket()) {
            sock.setSoTimeout((int) READ_TIMEOUT.toMillis());
            sock.connect(addr, (int) CONNECT_TIMEOUT.toMillis());
            var out = sock.getOutputStream();
            var in = sock.getInputStream();

            // Handshake
            out.write(SETUP1); out.flush(); drain(in);
            out.write(SETUP2); out.flush(); drain(in);
            out.write(SETUP3); out.flush(); drain(in);

            for (String code : codes) {
                out.write(buildRequest(code, period.code, 0, count));
                out.flush();
                results.put(code, readBars(in, period));
            }
        }
        return results;
    }

    private static byte[] buildRequest(String code, int category, int start, int count) {
        int market = code.startsWith("6") || code.startsWith("9") ? 1 : 0;
        byte[] cb = new byte[6];
        byte[] raw = code.getBytes();
        System.arraycopy(raw, 0, cb, 0, Math.min(raw.length, 6));
        ByteBuffer b = ByteBuffer.allocate(38).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) 0x010C); b.putInt(0x01016408);
        b.putShort((short) 0x001C); b.putShort((short) 0x001C); b.putShort((short) 0x052D);
        b.putShort((short) market); b.put(cb); b.putShort((short) category); b.putShort((short) 1);
        b.putShort((short) start); b.putShort((short) count);
        b.putInt(0); b.putInt(0); b.putShort((short) 0);
        return b.array();
    }

    private static void drain(InputStream in) throws IOException {
        byte[] hdr = readFully(in, 16);
        ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        hb.getInt(); hb.getInt(); hb.getInt();
        int zs = Short.toUnsignedInt(hb.getShort());
        if (zs > 0) readFully(in, zs);
    }

    private static List<KLineEntry> readBars(InputStream in, Period period) throws IOException {
        byte[] hdr = readFully(in, 16);
        ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        hb.getInt(); hb.getInt(); hb.getInt();
        int zipSize = Short.toUnsignedInt(hb.getShort());
        int unzipSize = Short.toUnsignedInt(hb.getShort());
        byte[] body = readFully(in, zipSize);
        if (zipSize != unzipSize) {
            try {
                Inflater inf = new Inflater();
                inf.setInput(body);
                byte[] tmp = new byte[unzipSize];
                int r = inf.inflate(tmp);
                body = Arrays.copyOf(tmp, r);
                inf.end();
            } catch (DataFormatException e) { throw new IOException(e); }
        }
        return parseBars(body);
    }

    /**
     * Parses the decompressed bar response body.
     * Matches tdxpy's parser/std/get_security_bars.py exactly.
     */
    static List<KLineEntry> parseBars(byte[] data) {
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (buf.remaining() < 2) return List.of();
        int count = Short.toUnsignedInt(buf.getShort());
        if (count == 0 || count > 800) return List.of();

        List<KLineEntry> entries = new ArrayList<>(Math.min(count, 800));
        int preDiffBase = 0;

        for (int i = 0; i < count; i++) {
            try {
                // Date: 4 bytes, YYYYMMDD integer (daily/weekly/monthly K-line)
                int zipDay = buf.getInt();
                int year  = zipDay / 10000;
                int month = (zipDay % 10000) / 100;
                int day   = zipDay % 100;

                // Prices: encoded as variable-length signed diffs (UTF-8-like)
                int priceOpenDiff  = readPrice(buf);
                int priceCloseDiff = readPrice(buf);
                int priceHighDiff  = readPrice(buf);
                int priceLowDiff   = readPrice(buf);

                // Volume + Amount: unsigned 32-bit
                long volume = Integer.toUnsignedLong(buf.getInt());
                long amount = Integer.toUnsignedLong(buf.getInt());

                // Decode diff → absolute price (×1000)
                double open  = (preDiffBase + priceOpenDiff) / 1000.0;
                priceOpenDiff += preDiffBase;
                double close = (priceOpenDiff + priceCloseDiff) / 1000.0;
                double high  = (priceOpenDiff + priceHighDiff) / 1000.0;
                double low   = (priceOpenDiff + priceLowDiff) / 1000.0;
                preDiffBase  = priceOpenDiff + priceCloseDiff;

                entries.add(new KLineEntry(
                    LocalDate.of(year, month, day),
                    bd(open), bd(high), bd(low), bd(close), volume, bd(amount)
                ));
            } catch (BufferUnderflowException e) {
                LOG.warn("parseBars truncated at entry {}/{} after {} bars", i, count, entries.size());
                break;
            }
        }
        return List.copyOf(entries);
    }

    /**
     * TDX variable-length signed integer encoding (UTF-8-like).
     * Matches tdxpy.helper.get_price exactly.
     */
    private static int readPrice(ByteBuffer data) {
        int bdata = data.get() & 0xFF;
        int intData = bdata & 0x3F;
        boolean sign = (bdata & 0x40) != 0;
        int posByte = 6;

        if ((bdata & 0x80) != 0) {
            while (true) {
                bdata = data.get() & 0xFF;
                intData += (bdata & 0x7F) << posByte;
                posByte += 7;
                if ((bdata & 0x80) == 0) break;
            }
        }
        return sign ? -intData : intData;
    }

    private static BigDecimal bd(double v) { return new BigDecimal(String.format("%.2f", v)); }
    private static BigDecimal bd(long v)   { return new BigDecimal(v); }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] b = new byte[len]; int off = 0;
        while (off < len) { int n = in.read(b, off, len-off); if (n<0) throw new EOFException(); off += n; }
        return b;
    }

    private static byte[] hexToBytes(String hex) {
        hex = hex.replaceAll("\\s", "");
        byte[] b = new byte[hex.length()/2];
        for (int i=0;i<b.length;i++) b[i] = (byte) Integer.parseInt(hex.substring(i*2,i*2+2), 16);
        return b;
    }

    /** 服务器验证结果缓存 — 避免每只股票都重复 TCP+取数验证。 */
    private static final long SERVER_TTL_MS = 300_000;
    private volatile InetSocketAddress cachedAddr;
    private volatile long cachedAt;

    private InetSocketAddress findServer() throws IOException {
        long now = System.currentTimeMillis();
        var cached = cachedAddr;
        if (cached != null && now - cachedAt < SERVER_TTL_MS) {
            return cached;
        }
        List<String> errors = new ArrayList<>();
        for (String[] s : SERVERS) {
            var addr = new InetSocketAddress(s[0], PORT);
            try {
                // 1. TCP 握手
                try (var sk = new Socket()) { sk.connect(addr, (int) CONNECT_TIMEOUT.toMillis()); }
                // 2. 真实取数验证：拉一根 K 线确认 server 可用
                validateServer(addr);
                cachedAddr = addr;
                cachedAt = now;
                return addr;
            } catch (IOException e) {
                errors.add(s[0] + ": " + e.getMessage());
                cachedAddr = null; // 失效缓存，下次重新探测
            }
        }
        throw new IOException("All mootdx servers unreachable: " + errors);
    }

    /** 真实取数验证 — 拉 000001 最近 1 根 K 线确认 server 可用。 */
    private void validateServer(InetSocketAddress addr) throws IOException {
        MootdxRateLimiter.INSTANCE.acquire();
        try (var sock = new Socket()) {
            sock.setSoTimeout((int) READ_TIMEOUT.toMillis());
            sock.connect(addr, (int) CONNECT_TIMEOUT.toMillis());
            var out = sock.getOutputStream();
            var in = sock.getInputStream();

            // 握手
            out.write(SETUP1); out.flush(); drain(in);
            out.write(SETUP2); out.flush(); drain(in);
            out.write(SETUP3); out.flush(); drain(in);

            // 请求 000001 最近 1 根日线（category=9=DAILY）
            out.write(buildRequest("000001", 9, 0, 1));
            out.flush();

            // 读取并验证
            var bars = readBars(in, Period.DAILY);
            if (bars.isEmpty()) {
                throw new IOException("server returned 0 K-line bars");
            }
            LOG.debug("Mootdx validated {}: {} bars, latest={}", addr, bars.size(), bars.get(bars.size()-1).date());
        }
    }
}
