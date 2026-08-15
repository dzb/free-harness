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
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;

import static com.jujin.agent.data.DataUtils.*;
import com.jujin.agent.data.client.TencentQuoteClient;
import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.GlobalQuote;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.http.HttpRequester;

/**
 * Fetches US stock quotes — Sina Finance primary, Tencent fallback.
 * Sina: gb_XXXX → 36 fields (name, price, change%, PE, EPS, 52w, market cap).
 */
public final class UsQuoteClient {

    private static final Charset GBK = Charset.forName("GBK");

    private static final Logger LOG = LoggerFactory.getLogger(UsQuoteClient.class);

    private final com.jujin.agent.data.http.HttpRequester http;
    private final TencentQuoteClient tencent;

    public UsQuoteClient(TencentQuoteClient tencent) {
        this(tencent, com.jujin.agent.data.http.AgentHttpClient.defaultInstance());
    }

    @Inject
    public UsQuoteClient(TencentQuoteClient tencent, com.jujin.agent.data.http.HttpRequester http) {
        this.tencent = tencent;
        this.http = http;
    }

    /** Fetch a single US stock quote (Sina → Tencent fallback). */
    public GlobalQuote fetch(String ticker) throws IOException, InterruptedException {
        try {
            return fetchSina(ticker);
        } catch (Exception e) {
            LOG.debug("Sina US quote fetch failed for {}: {}", ticker, e.getMessage());
        }
        return tencent.fetchOne(StockIdentity.of(ticker, Market.US));
    }

    /** Batch fetch from Sina with Tencent fallback for failures. */
    public Map<String, GlobalQuote> fetchBatch(List<String> tickers) throws IOException, InterruptedException {
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        try {
            results.putAll(fetchSinaBatch(tickers));
        } catch (Exception e) {
            LOG.debug("Sina US batch quote fetch failed: {}", e.getMessage());
        }
        for (String t : tickers) {
            if (!results.containsKey(t)) {
                try {
                    var q = tencent.fetchOne(StockIdentity.of(t, Market.US));
                    if (q != null) results.put(t, q);
                } catch (Exception e) {
                    LOG.debug("Tencent US fallback fetch failed for {}: {}", t, e.getMessage());
                }
            }
        }
        return results;
    }

    // ═══════════════════════════════════════════════════════════════
    // Sina Finance
    // ═══════════════════════════════════════════════════════════════

    public GlobalQuote fetchSina(String ticker) throws IOException, InterruptedException {
        var results = fetchSinaBatch(List.of(ticker));
        return results.getOrDefault(ticker, null);
    }

    public Map<String, GlobalQuote> fetchSinaBatch(List<String> tickers) throws IOException, InterruptedException {
        Map<String, GlobalQuote> results = new LinkedHashMap<>();
        for (String t : tickers) {
            String url = "https://hq.sinajs.cn/list=gb_" + t.toLowerCase(Locale.ROOT);
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("Referer", "https://finance.sina.com.cn/")
                .header("User-Agent", UA).GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
            var q = parseSina(t, resp.body());
            if (q != null) results.put(t, q);
        }
        return results;
    }

    private GlobalQuote parseSina(String ticker, String body) {
        Matcher m = QUOTED.matcher(body);
        if (!m.find()) return null;
        String[] f = m.group(1).split(",");
        if (f.length < 30) return null;
        try {
            return GlobalQuote.builder(StockIdentity.of(ticker, Market.US))
                .name(field(f,0)).curPrice(bd(f, 1)).changePct(bd(f, 2))
                .open(bd(f, 5)).high(bd(f, 6)).low(bd(f, 7))
                .high52w(bd(f, 8)).low52w(bd(f, 9))
                .volume(lng(f, 10)).marketCap(bd(f, 12))
                .eps(bd(f, 13)).pe(bd(f, 14)).lastClose(bd(f, 26))
                .source("sina").build();
        } catch (Exception e) { return null; }
    }
}
