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
 * Fetches HK stock real-time quotes from Tencent Finance and Sina Finance.
 * Tencent: r_hkXXXXX → 78 fields (richest — PE, PB, 52w, market cap, Chinese+English name)
 * Sina: rt_hkXXXXX → 25 fields (lightweight fallback)
 */
public final class HkQuoteClient {

    private static final Charset GBK = Charset.forName("GBK");
    private static final String UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36";
    private static final Pattern SINA_PAT = Pattern.compile("\"(.+)\"");

    private final HttpClient http;

    public HkQuoteClient() {
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    // ═══════════════════════════════════════════════════════════════
    // Tencent Finance (primary — 78 fields, richest)
    // ═══════════════════════════════════════════════════════════════

    /** Fetch a single HK stock quote from Tencent. */
    public GlobalQuote fetchTencent(String code) throws IOException, InterruptedException {
        String norm = TickerNormalizer.normalize(code, Market.HK);
        if (norm.isEmpty()) throw new IllegalArgumentException("Invalid HK code: " + code);
        String url = "https://qt.gtimg.cn/q=r_hk" + norm;
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8)).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        return parseTencent(norm, resp.body());
    }

    /** Batch fetch HK quotes from Tencent. */
    public Map<String, GlobalQuote> fetchTencentBatch(List<String> codes) throws IOException, InterruptedException {
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        for (String c : codes) {
            try {
                var q = fetchTencent(c);
                if (q != null) results.put(q.code(), q);
            } catch (Exception ignored) {}
        }
        return results;
    }

    private GlobalQuote parseTencent(String code, String body) {
        Matcher m = SINA_PAT.matcher(body);
        if (!m.find()) return null;
        String[] f = m.group(1).split("~");
        if (f.length < 50) return null;
        try {
            return GlobalQuote.builder(code, Market.HK)
                .name(nvl(f, 1))
                .curPrice(bd(f, 3))
                .lastClose(bd(f, 4))
                .open(bd(f, 5))
                .volume(lng(f, 6))
                .high(bd(f, 33))
                .low(bd(f, 34))
                .high52w(bd(f, 35))
                .low52w(bd(f, 36))
                .amount(bd(f, 37))          // 成交额(港元)
                .pe(bd(f, 39))
                .pb(bd(f, 56))
                .marketCap(bd(f, 44))       // 亿港元
                .changePct(bd(f, 32))
                .timestamp(Instant.now())
                .source("tencent")
                .build();
        } catch (Exception e) { return null; }
    }

    // ═══════════════════════════════════════════════════════════════
    // Sina Finance (fallback — 25 fields)
    // ═══════════════════════════════════════════════════════════════

    /** Fetch a single HK stock quote from Sina. */
    public GlobalQuote fetchSina(String code) throws IOException, InterruptedException {
        String norm = TickerNormalizer.normalize(code, Market.HK);
        if (norm.isEmpty()) throw new IllegalArgumentException("Invalid HK code: " + code);
        String url = "https://hq.sinajs.cn/list=rt_hk" + norm;
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("Referer", "https://finance.sina.com.cn/")
            .header("User-Agent", UA)
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        return parseSina(norm, resp.body());
    }

    private GlobalQuote parseSina(String code, String body) {
        Matcher m = SINA_PAT.matcher(body);
        if (!m.find()) return null;
        String[] f = m.group(1).split(",");
        if (f.length < 15) return null;
        try {
            return GlobalQuote.builder(code, Market.HK)
                .name(nvl(f, 1))
                .open(bd(f, 2))
                .lastClose(bd(f, 3))
                .high(bd(f, 4))
                .low(bd(f, 5))
                .curPrice(bd(f, 6))
                .changePct(bd(f, 8))
                .amount(bd(f, 11))
                .volume(lng(f, 12))
                .timestamp(Instant.now())
                .source("sina")
                .build();
        } catch (Exception e) { return null; }
    }

    // ═══════════════════════════════════════════════════════════════
    // Unified (Tencent first, Sina fallback)
    // ═══════════════════════════════════════════════════════════════

    public GlobalQuote fetch(String code) throws IOException, InterruptedException {
        GlobalQuote q = null;
        try { q = fetchTencent(code); } catch (Exception ignored) {}
        if (q != null) return q;
        try { return fetchSina(code); } catch (Exception ignored) {}
        return null;
    }

    public Map<String, GlobalQuote> fetchBatch(List<String> codes) throws IOException, InterruptedException {
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        try { results.putAll(fetchTencentBatch(codes)); } catch (Exception ignored) {}
        // Fall through to Sina for any missing
        for (String c : codes) {
            if (results.containsKey(c)) continue;
            try { var q = fetchSina(c); if (q != null) results.put(c, q); } catch (Exception ignored) {}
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
