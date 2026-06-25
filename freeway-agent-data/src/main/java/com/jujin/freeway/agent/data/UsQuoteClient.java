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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches US stock real-time quotes from Sina Finance and Tencent Finance.
 * Sina: gb_XXXX → 36 fields (name, price, change%, PE, EPS, 52w range, market cap)
 * Tencent: usXXXX → 71 fields (Chinese name, English name, PE, PB, 52w range)
 */
public final class UsQuoteClient {

    private static final Charset GBK = Charset.forName("GBK");
    private static final String UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36";
    private static final Pattern SINA_PAT = Pattern.compile("\"(.+)\"");

    private final HttpClient http;

    public UsQuoteClient() {
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    // ═══════════════════════════════════════════════════════════════
    // Sina Finance (primary — has Chinese name, EPS, PE)
    // ═══════════════════════════════════════════════════════════════

    /** Fetch a single US stock quote from Sina. */
    public GlobalQuote fetchSina(String ticker) throws IOException, InterruptedException {
        var results = fetchSinaBatch(List.of(ticker));
        return results.getOrDefault(ticker, null);
    }

    /** Batch fetch US stock quotes from Sina. */
    public Map<String, GlobalQuote> fetchSinaBatch(List<String> tickers) throws IOException, InterruptedException {
        if (tickers.isEmpty()) return Map.of();
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        for (String t : tickers) {
            String url = "https://hq.sinajs.cn/list=gb_" + t.toLowerCase(java.util.Locale.ROOT);
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("Referer", "https://finance.sina.com.cn/")
                .header("User-Agent", UA)
                .GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
            var q = parseSina(t, resp.body());
            if (q != null) results.put(t, q);
        }
        return results;
    }

    private GlobalQuote parseSina(String ticker, String body) {
        Matcher m = SINA_PAT.matcher(body);
        if (!m.find()) return null;
        String[] f = m.group(1).split(",");
        if (f.length < 30) return null;
        try {
            return GlobalQuote.builder(ticker, Market.US)
                .name(nvl(f, 0))
                .curPrice(bd(f, 1))
                .changePct(bd(f, 2))
                .open(bd(f, 5))
                .high(bd(f, 6))
                .low(bd(f, 7))
                .high52w(bd(f, 8))
                .low52w(bd(f, 9))
                .volume(lng(f, 10))
                .marketCap(bd(f, 12))
                .eps(bd(f, 13))
                .pe(bd(f, 14))
                .lastClose(bd(f, 26))
                .source("sina")
                .build();
        } catch (Exception e) { return null; }
    }

    // ═══════════════════════════════════════════════════════════════
    // Tencent Finance (fallback — more fields, English name)
    // ═══════════════════════════════════════════════════════════════

    /** Fetch a single US stock quote from Tencent. */
    public GlobalQuote fetchTencent(String ticker) throws IOException, InterruptedException {
        var results = fetchTencentBatch(List.of(ticker));
        return results.getOrDefault(ticker, null);
    }

    /** Batch fetch US stock quotes from Tencent. */
    public Map<String, GlobalQuote> fetchTencentBatch(List<String> tickers) throws IOException, InterruptedException {
        if (tickers.isEmpty()) return Map.of();
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        for (String t : tickers) {
            String url = "https://qt.gtimg.cn/q=us" + t.toUpperCase(java.util.Locale.ROOT);
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(8)).GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
            var q = parseTencent(t, resp.body());
            if (q != null) results.put(t, q);
        }
        return results;
    }

    private GlobalQuote parseTencent(String ticker, String body) {
        Matcher m = SINA_PAT.matcher(body);
        if (!m.find()) return null;
        String[] f = m.group(1).split("~");
        if (f.length < 50) return null;
        try {
            return GlobalQuote.builder(ticker, Market.US)
                .name(nvl(f, 1))
                .curPrice(bd(f, 3))
                .lastClose(bd(f, 4))
                .open(bd(f, 5))
                .volume(lng(f, 6))
                .high(bd(f, 33))
                .low(bd(f, 34))
                .high52w(bd(f, 35))
                .low52w(bd(f, 36))
                .changePct(bd(f, 32))
                .marketCap(bd(f, 44))
                .pe(bd(f, 53))
                .pb(bd(f, 56))
                .timestamp(Instant.now())
                .source("tencent")
                .build();
        } catch (Exception e) { return null; }
    }

    // ═══════════════════════════════════════════════════════════════
    // Unified (tries Sina first, falls back to Tencent)
    // ═══════════════════════════════════════════════════════════════

    /** Fetch quote trying Sina first, then Tencent. */
    public GlobalQuote fetch(String ticker) throws IOException, InterruptedException {
        try { return fetchSina(ticker); } catch (Exception ignored) {}
        return fetchTencent(ticker);
    }

    /** Batch fetch from Sina with Tencent fallback for failures. */
    public Map<String, GlobalQuote> fetchBatch(List<String> tickers) throws IOException, InterruptedException {
        var results = new LinkedHashMap<String, GlobalQuote>();
        List<String> remaining = new ArrayList<>();
        try { results.putAll(fetchSinaBatch(tickers)); } catch (Exception ignored) {}
        for (String t : tickers) {
            if (!results.containsKey(t)) remaining.add(t);
        }
        if (!remaining.isEmpty()) {
            try { results.putAll(fetchTencentBatch(remaining)); } catch (Exception ignored) {}
        }
        return results;
    }

    // ── helpers ──────────────────────────────────────────────
    private static String nvl(String[] f, int i) { return i < f.length ? f[i].strip() : ""; }
    private static BigDecimal bd(String[] f, int i) {
        String v = nvl(f, i); return v.isEmpty() ? null : new BigDecimal(v);
    }
    private static long lng(String[] f, int i) {
        String v = nvl(f, i); return v.isEmpty() ? 0L : Long.parseLong(v);
    }
}
