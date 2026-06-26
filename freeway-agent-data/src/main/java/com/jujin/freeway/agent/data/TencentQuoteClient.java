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
import java.util.stream.Collectors;

import static com.jujin.freeway.agent.data.DataUtils.*;

/**
 * Fetches real-time quotes from Tencent Finance HTTP API — multi-market (CN/US/HK).
 * Zero auth, batch-capable, GBK-encoded responses.
 *
 * <p>URL format: {@code http://qt.gtimg.cn/q=sh600519,usAAPL,r_hk00700}
 * (comma-separated, cross-market batching supported).
 */
public final class TencentQuoteClient {

    private static final String URL_PREFIX = "http://qt.gtimg.cn/q=";
    private static final Charset GBK = Charset.forName("GBK");
    private static final Pattern QUOTED = Pattern.compile("\"(.+)\"");

    private final HttpClient http;

    public TencentQuoteClient() {
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    // ═══════════════════════════════════════════════════════════════
    // Public API
    // ═══════════════════════════════════════════════════════════════

    /** Fetch a single quote. Auto-detects market from code format. */
    public GlobalQuote fetchOne(String code) throws IOException, InterruptedException {
        return fetchOne(code, Market.detect(code));
    }

    /** Fetch a single quote for a known market. */
    public GlobalQuote fetchOne(String code, Market market) throws IOException, InterruptedException {
        var results = fetch(List.of(code), market);
        return results.getOrDefault(code, null);
    }

    /** Batch fetch — auto-detect market from each code. */
    public Map<String, GlobalQuote> fetch(List<String> codes) throws IOException, InterruptedException {
        return fetch(codes, null);
    }

    /** Batch fetch for a known market (pass null to auto-detect per code). */
    public Map<String, GlobalQuote> fetch(List<String> codes, Market market) throws IOException, InterruptedException {
        if (codes.isEmpty()) return Map.of();
        String q = codes.stream()
            .map(c -> tencentSymbol(c, market != null ? market : Market.detect(c)))
            .collect(Collectors.joining(","));
        var req = HttpRequest.newBuilder().uri(URI.create(URL_PREFIX + q))
            .timeout(Duration.ofSeconds(8)).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        return parse(resp.body(), codes, market);
    }

    // ═══════════════════════════════════════════════════════════════
    // Parsing
    // ═══════════════════════════════════════════════════════════════

    private Map<String, GlobalQuote> parse(String body, List<String> codes, Market explicitMarket) {
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        String[] lines = body.split(";\\s*\\r?\\n");
        for (String line : lines) {
            if (line.isBlank() || !line.contains("~")) continue;
            line = line.strip();
            Matcher m = QUOTED.matcher(line);
            if (!m.find()) continue;
            String[] f = m.group(1).split("~");
            if (f.length < 30) continue;

            Market market = explicitMarket;
            String code;
            if (market == null) {
                // Detect from the Tencent symbol prefix in the response key
                int eq = line.indexOf('=');
                String key = eq > 0 ? line.substring(0, eq).strip() : "";
                code = f.length > 2 ? f[2].strip() : "";
                market = Market.detect(code);
            } else {
                code = f.length > 2 ? f[2].strip() : "";
            }
            if (code.isBlank()) continue;

            try {
                GlobalQuote q = (market == Market.CN)
                    ? parseCn(code, f) : parseGlobal(code, market, f);
                if (q != null) results.put(TickerNormalizer.normalize(code, market), q);
            } catch (Exception ignored) {}
        }
        return results;
    }

    /** Parse A-share format (50+ fields, different field layout). */
    private GlobalQuote parseCn(String code, String[] f) {
        return GlobalQuote.builder(code, Market.CN)
            .name(nvl(f, 1))
            .curPrice(bd(f, 3)).lastClose(bd(f, 4))
            .open(bd(f, 5)).high(bd(f, 33)).low(bd(f, 34))
            .volume(lng(f, 6)).amount(bd(f, 37))
            .pe(bd(f, 39)).pb(bd(f, 46))
            .totalValue(bd(f, 45)).circulateValue(bd(f, 44))
            .turnover(f.length > 38 ? Double.parseDouble(nvl(f, 38)) : 0)
            .highLimit(bd(f, 47)).lowLimit(bd(f, 48))
            .changePct(bd(f, 32))
            .timestamp(Instant.now()).source("tencent")
            .build();
    }

    /** Parse US/HK format (71-78 fields, same layout). */
    private GlobalQuote parseGlobal(String code, Market market, String[] f) {
        return GlobalQuote.builder(code, market)
            .name(nvl(f, 1))
            .curPrice(bd(f, 3)).lastClose(bd(f, 4))
            .open(bd(f, 5)).volume(lng(f, 6))
            .high(bd(f, 33)).low(bd(f, 34))
            .high52w(bd(f, 35)).low52w(bd(f, 36))
            .changePct(bd(f, 32))
            .marketCap(bd(f, 44)).pe(bd(f, 53)).pb(bd(f, 56))
            .timestamp(Instant.now()).source("tencent")
            .build();
    }

    // ═══════════════════════════════════════════════════════════════
    // Symbol mapping
    // ═══════════════════════════════════════════════════════════════

    static String tencentSymbol(String code, Market market) {
        return switch (market) {
            case US -> "us" + code.toUpperCase(java.util.Locale.ROOT);
            case HK -> "r_hk" + code;
            case CN -> TickerNormalizer.qualified(code);
        };
    }
}
