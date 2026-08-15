package com.jujin.agent.data.client;

import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;

import static com.jujin.agent.data.DataUtils.*;
import com.jujin.agent.data.client.TencentQuoteClient;
import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.GlobalQuote;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.TickerNormalizer;
import com.jujin.agent.data.http.HttpRequester;

/**
 * Fetches HK stock quotes — Tencent primary (78 fields), Sina fallback (25 fields).
 */
public final class HkQuoteClient {

    private static final Charset GBK = Charset.forName("GBK");

    private static final Logger LOG = LoggerFactory.getLogger(HkQuoteClient.class);

    private final com.jujin.agent.data.http.HttpRequester http;
    private final TencentQuoteClient tencent;

    public HkQuoteClient(TencentQuoteClient tencent) {
        this(tencent, com.jujin.agent.data.http.AgentHttpClient.defaultInstance());
    }

    @Inject
    public HkQuoteClient(TencentQuoteClient tencent, com.jujin.agent.data.http.HttpRequester http) {
        this.tencent = tencent;
        this.http = http;
    }

    /** Fetch a single HK stock quote (Tencent → Sina fallback). */
    public GlobalQuote fetch(String code) throws IOException, InterruptedException {
        GlobalQuote q = null;
        try {
            q = tencent.fetchOne(StockIdentity.of(code, Market.HK));
        } catch (Exception e) {
            LOG.debug("Tencent HK quote fetch failed for {}: {}", code, e.getMessage());
        }
        if (q != null) return q;
        try {
            return fetchSina(code);
        } catch (Exception e) {
            LOG.debug("Sina HK quote fetch failed for {}: {}", code, e.getMessage());
        }
        return null;
    }

    /** Batch fetch — Tencent with Sina fallback. */
    public Map<String, GlobalQuote> fetchBatch(List<String> codes) throws IOException, InterruptedException {
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        try {
            results.putAll(tencent.fetch(codes, Market.HK));
        } catch (Exception e) {
            LOG.debug("Tencent HK batch quote fetch failed: {}", e.getMessage());
        }
        for (String c : codes) {
            if (results.containsKey(c)) continue;
            try {
                var q = fetchSina(c);
                if (q != null) results.put(c, q);
            } catch (Exception e) {
                LOG.debug("Sina HK fallback fetch failed for {}: {}", c, e.getMessage());
            }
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
            return GlobalQuote.builder(StockIdentity.of(code, Market.HK))
                .name(field(f,1)).open(bd(f, 2)).lastClose(bd(f, 3))
                .high(bd(f, 4)).low(bd(f, 5)).curPrice(bd(f, 6))
                .changePct(bd(f, 8)).amount(bd(f, 11)).volume(lng(f, 12))
                .source("sina").build();
        } catch (Exception e) { return null; }
    }
}
