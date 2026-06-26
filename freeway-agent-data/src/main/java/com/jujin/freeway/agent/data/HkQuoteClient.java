package com.jujin.freeway.agent.data;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.jujin.freeway.agent.data.DataUtils.*;

/**
 * Fetches HK stock quotes — Tencent primary (78 fields), Sina fallback (25 fields).
 */
public final class HkQuoteClient {

    private static final Charset GBK = Charset.forName("GBK");
    private static final String UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36";
    private static final Pattern QUOTED = Pattern.compile("\"(.+)\"");

    private final HttpClient http;
    private final TencentQuoteClient tencent;

    public HkQuoteClient() {
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        this.tencent = new TencentQuoteClient();
    }

    /** Fetch a single HK stock quote (Tencent → Sina fallback). */
    public GlobalQuote fetch(String code) throws IOException, InterruptedException {
        GlobalQuote q = null;
        try { q = tencent.fetchOne(code, Market.HK); } catch (Exception ignored) {}
        if (q != null) return q;
        try { return fetchSina(code); } catch (Exception ignored) {}
        return null;
    }

    /** Batch fetch — Tencent with Sina fallback. */
    public Map<String, GlobalQuote> fetchBatch(List<String> codes) throws IOException, InterruptedException {
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        try {
            results.putAll(tencent.fetch(codes, Market.HK));
        } catch (Exception ignored) {}
        for (String c : codes) {
            if (results.containsKey(c)) continue;
            try { var q = fetchSina(c); if (q != null) results.put(c, q); } catch (Exception ignored) {}
        }
        return results;
    }

    // ═══════════════════════════════════════════════════════════════
    // Sina Finance (fallback)
    // ═══════════════════════════════════════════════════════════════

    public GlobalQuote fetchSina(String code) throws IOException, InterruptedException {
        String norm = TickerNormalizer.normalize(code, Market.HK);
        if (norm.isEmpty()) throw new IllegalArgumentException("Invalid HK code: " + code);
        var req = HttpRequest.newBuilder()
            .uri(URI.create("https://hq.sinajs.cn/list=rt_hk" + norm))
            .timeout(Duration.ofSeconds(8))
            .header("Referer", "https://finance.sina.com.cn/")
            .header("User-Agent", UA).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        return parseSina(norm, resp.body());
    }

    private GlobalQuote parseSina(String code, String body) {
        Matcher m = QUOTED.matcher(body);
        if (!m.find()) return null;
        String[] f = m.group(1).split(",");
        if (f.length < 15) return null;
        try {
            return GlobalQuote.builder(code, Market.HK)
                .name(field(f,1)).open(bd(f, 2)).lastClose(bd(f, 3))
                .high(bd(f, 4)).low(bd(f, 5)).curPrice(bd(f, 6))
                .changePct(bd(f, 8)).amount(bd(f, 11)).volume(lng(f, 12))
                .source("sina").build();
        } catch (Exception e) { return null; }
    }
}
