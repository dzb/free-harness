package com.jujin.harness.data.client;

import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.GlobalQuote;
import com.jujin.harness.data.http.AgentHttpClient;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.StockIdentity;
import com.jujin.harness.data.TickerNormalizer;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.charset.Charset;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Fetches real-time quotes from Tencent Finance HTTP API — multi-market (CN/US/HK).
 * Zero auth, batch-capable, GBK-encoded responses.
 *
 * <p>URL format: {@code http://qt.gtimg.cn/q=sh600519,usAAPL,r_hk00700}
 * (comma-separated, cross-market batching supported).
 */
public final class TencentQuoteClient {

    private static final String URL_PREFIX = "https://qt.gtimg.cn/q=";
    private static final Charset GBK = Charset.forName("GBK");

    private static final Logger LOG = LoggerFactory.getLogger(TencentQuoteClient.class);

    private final com.jujin.harness.data.http.AgentHttpClient http;

    public TencentQuoteClient() {
        this(com.jujin.harness.data.http.AgentHttpClient.defaultInstance());
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public TencentQuoteClient(com.jujin.harness.data.http.AgentHttpClient http) {
        this.http = http;
    }

    // ═══════════════════════════════════════════════════════════════
    // Public API
    // ═══════════════════════════════════════════════════════════════

    /** Fetch a single quote. Auto-detects market from code format. */
    public GlobalQuote fetchOne(String code) throws IOException, InterruptedException {
        return fetchOne(StockIdentity.of(code, Market.detect(code)));
    }

    /** Fetch a single quote. */
    public GlobalQuote fetchOne(StockIdentity stock) throws IOException, InterruptedException {
        var results = fetch(List.of(stock.code()), stock.market());
        return results.getOrDefault(stock.code(), null);
    }

    /** Batch fetch — auto-detect market from each code. */
    public Map<String, GlobalQuote> fetch(List<String> codes) throws IOException, InterruptedException {
        return fetch(codes, null);
    }

    /** Batch fetch for a known market (pass null to auto-detect per code). */
    public Map<String, GlobalQuote> fetch(List<String> codes, Market market) throws IOException, InterruptedException {
        if (codes.isEmpty()) return Map.of();
        // 熔断开启 → 跳过腾讯（调用方走备用源），避免硬闯冷却
        if (TencentRateLimiter.INSTANCE.isBlocked()) {
            LOG.debug("Tencent quote skipped — rate limiter blocked");
            return Map.of();
        }
        String q = codes.stream()
            .map(c -> tencentSymbol(c, market != null ? market : Market.detect(c)))
            .collect(Collectors.joining(","));
        TencentRateLimiter.INSTANCE.acquire();
        var req = HttpRequest.newBuilder().uri(URI.create(URL_PREFIX + q))
            .timeout(Duration.ofSeconds(8)).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        if (resp.statusCode() != 200) {
            TencentRateLimiter.INSTANCE.noteStatus(resp.statusCode());
            return Map.of();
        }
        var results = parse(resp.body(), codes, market);
        TencentRateLimiter.INSTANCE.noteSuccess();
        return results;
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
            Matcher m = DataUtils.QUOTED.matcher(line);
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
            } catch (Exception e) {
                LOG.debug("Failed to parse Tencent quote line for {}: {}", code, e.getMessage());
            }
        }
        return results;
    }

    /** Parse A-share format (50+ fields, different field layout). */
    private GlobalQuote parseCn(String code, String[] f) {
        return GlobalQuote.builder(StockIdentity.of(code, Market.CN))
            .name(DataUtils.field(f, 1))
            .curPrice(DataUtils.bd(f, 3)).lastClose(DataUtils.bd(f, 4))
            .open(DataUtils.bd(f, 5)).high(DataUtils.bd(f, 33)).low(DataUtils.bd(f, 34))
            .volume(DataUtils.lng(f, 6)).amount(DataUtils.bd(f, 37))
            .pe(DataUtils.bd(f, 39)).pb(DataUtils.bd(f, 46))
            .totalValue(DataUtils.bd(f, 45)).circulateValue(DataUtils.bd(f, 44))
            .turnover(f.length > 38 ? Double.parseDouble(DataUtils.field(f, 38)) : 0)
            .highLimit(DataUtils.bd(f, 47)).lowLimit(DataUtils.bd(f, 48))
            .changePct(DataUtils.bd(f, 32))
            .timestamp(Instant.now()).source("tencent")
            .build();
    }

    /** Parse US/HK format (71-78 fields, same layout). */
    private GlobalQuote parseGlobal(String code, Market market, String[] f) {
        return GlobalQuote.builder(StockIdentity.of(code, market))
            .name(DataUtils.field(f, 1))
            .curPrice(DataUtils.bd(f, 3)).lastClose(DataUtils.bd(f, 4))
            .open(DataUtils.bd(f, 5)).volume(DataUtils.lng(f, 6))
            .high(DataUtils.bd(f, 33)).low(DataUtils.bd(f, 34))
            .high52w(DataUtils.bd(f, 35)).low52w(DataUtils.bd(f, 36))
            .changePct(DataUtils.bd(f, 32))
            .marketCap(DataUtils.bd(f, 44)).pe(DataUtils.bd(f, 53)).pb(DataUtils.bd(f, 56))
            .timestamp(Instant.now()).source("tencent")
            .build();
    }

    // ═══════════════════════════════════════════════════════════════
    // Symbol mapping
    // ═══════════════════════════════════════════════════════════════

    static String tencentSymbol(String code, Market market) {
        return switch (market) {
            case US -> "us" + com.jujin.harness.data.TickerNormalizer
                .toSourceUs(code).toUpperCase(Locale.ROOT);
            case HK -> "r_hk" + code;
            case CN -> TickerNormalizer.qualified(code);
        };
    }
}
