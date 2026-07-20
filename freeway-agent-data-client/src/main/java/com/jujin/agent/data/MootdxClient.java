package com.jujin.agent.data;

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

public final class MootdxClient {

    private static final Logger LOG = LoggerFactory.getLogger(MootdxClient.class);

    private static final int PORT = 7709;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);

    private static final String[][] SERVERS = {
        {"119.97.185.59"}, {"124.70.133.119"}, {"116.205.183.150"},
        {"123.60.73.44"},  {"116.205.163.254"}, {"121.36.225.169"},
        {"123.60.70.228"}, {"124.71.9.153"},    {"110.41.147.114"},
        {"124.71.187.122"},
    };

    private static final byte[] SETUP1 = hexToBytes("0c0218930001030003000d0001");
    private static final byte[] SETUP2 = hexToBytes("0c0218940001030003000d0002");
    private static final byte[] SETUP3 = hexToBytes(
        "0c031899000120002000db0fd5d0c9ccd6a4a8af0000008fc22540130000d500c9ccbdf0d7ea00000002");

    public enum Period {
        DAILY(9), WEEKLY(5), MONTHLY(6);
        final int code; Period(int c) { this.code = c; }
    }

    public record KLineEntry(LocalDate date, BigDecimal open, BigDecimal high,
                             BigDecimal low, BigDecimal close, long volume, BigDecimal amount)
                             implements KLineBar {}

    public List<KLineEntry> kline(String code, Period period, int count) throws IOException {
        return kline(List.of(code), period, count).getOrDefault(code, List.of());
    }

    public Map<String, List<KLineEntry>> kline(List<String> codes, Period period, int count)
            throws IOException {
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

        for (int i = 0; i < count && buf.remaining() >= 20; i++) {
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

    private InetSocketAddress findServer() throws IOException {
        List<IOException> es = new ArrayList<>();
        for (String[] s : SERVERS) {
            try { var a = new InetSocketAddress(s[0], PORT);
                  try (var sk = new Socket()) { sk.connect(a, (int) CONNECT_TIMEOUT.toMillis()); }
                  return a; }
            catch (IOException e) { es.add(e); }
        }
        throw new IOException("All mootdx servers unreachable: " + es);
    }
}
