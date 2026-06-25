package com.jujin.freeway.agent.data;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Fetches real-time quotes from Tencent Finance HTTP API.
 * <p>
 * Endpoint: http://qt.gtimg.cn/q=sh600519,sz000858 (comma-separated, batch)
 * Response: GBK-encoded, tilde-separated name=value lines.
 * <p>
 * Covers: curPrice, lastClose, open, high, low, volume, amount,
 * peTTM, pb, totalValue, circulateValue, turnover, highLimit, lowLimit.
 */
public final class TencentQuoteClient {

    private static final String URL_PREFIX = "http://qt.gtimg.cn/q=";
    private static final Charset GBK = Charset.forName("GBK");
    private final HttpClient http;

    public TencentQuoteClient() {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    }

    /** Fetch quotes for a list of raw codes (e.g. ["600519", "000858"]). */
    public Map<String, StockQuote> fetch(List<String> codes) throws IOException, InterruptedException {
        if (codes.isEmpty()) return Map.of();
        String q = codes.stream()
            .map(TickerNormalizer::qualified)
            .collect(Collectors.joining(","));
        var req = HttpRequest.newBuilder()
            .uri(URI.create(URL_PREFIX + q))
            .timeout(Duration.ofSeconds(8))
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        return parse(resp.body());
    }

    /** Fetch a single stock quote. */
    public StockQuote fetchOne(String code) throws IOException, InterruptedException {
        return fetch(List.of(code)).get(code);
    }

    private Map<String, StockQuote> parse(String body) {
        Map<String, StockQuote> results = new LinkedHashMap<>();
        String[] lines = body.split(";\\s*\\r?\\n");
        for (String line : lines) {
            if (line.isBlank() || !line.contains("~")) continue;
            line = line.strip();
            // Each line: v_sh600519="1~贵州茅台~600519~..."
            int eq = line.indexOf('=');
            if (eq < 0) continue;
            String rawKey = line.substring(0, eq).strip();
            String rawVal = line.substring(eq + 1).strip();
            if (rawVal.startsWith("\"") && rawVal.endsWith("\"")) {
                rawVal = rawVal.substring(1, rawVal.length() - 1);
            }
            String[] fields = rawVal.split("~");
            if (fields.length < 50) continue;
            String code = fields.length > 2 ? fields[2].strip() : "";
            if (code.isBlank()) continue;
            try {
                var q = new StockQuote(
                    code,
                    nvl(fields, 1),
                    bd(fields, 3), bd(fields, 4),
                    bd(fields, 5), bd(fields, 33), bd(fields, 34),
                    lng(fields, 6), bd(fields, 37),
                    bd(fields, 39), bd(fields, 46),
                    bd(fields, 45), bd(fields, 44),
                    dbl(fields, 38),
                    bd(fields, 47), bd(fields, 48),
                    Instant.now()
                );
                results.put(code, q);
            } catch (Exception ignored) {}
        }
        return results;
    }

    private static String nvl(String[] f, int i) { return i < f.length ? f[i].strip() : ""; }
    private static BigDecimal bd(String[] f, int i) { String v = nvl(f, i); return v.isEmpty() ? null : new BigDecimal(v); }
    private static long lng(String[] f, int i) { String v = nvl(f, i); return v.isEmpty() ? 0L : Long.parseLong(v); }
    private static double dbl(String[] f, int i) { String v = nvl(f, i); return v.isEmpty() ? 0.0 : Double.parseDouble(v); }
}
