package com.jujin.agent.data;

import com.jujin.agent.data.db.SectorCache;
import com.jujin.agent.data.db.SectorCache.SectorEntry;
import com.jujin.agent.data.StockIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Derives sector/industry performance from component stock price changes.
 *
 * <p>Uses the working Tencent quote API ({@code qt.gtimg.cn}) for stock prices
 * and Fuyao/StockInfoEnricher for concept-to-stock mappings.
 * No dependency on East Money push2 API.
 *
 * <p>This is a fallback when East Money sector rankings are unavailable.
 * Results are stored in {@link SectorCache} for consistency with the
 * existing sector acceleration pipeline.
 */
public final class SectorDerivedService {

    private static final Logger LOG = LoggerFactory.getLogger(SectorDerivedService.class);

    private final StockInfoEnricher enricher;
    private final WatchlistStore watchlistStore;
    private final SectorCache sectorCache;
    private final HttpClient http;

    public SectorDerivedService(StockInfoEnricher enricher, WatchlistStore watchlistStore,
                                SectorCache sectorCache) {
        this.enricher = enricher;
        this.watchlistStore = watchlistStore;
        this.sectorCache = sectorCache;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    }

    /**
     * Derive today's concept sector performance from watchlist stock prices.
     * @return number of concept entries stored
     */
    public int deriveAndStore() {
        try {
            var result = derive();
            if (!result.isEmpty()) {
                sectorCache.append("derived", "concept", LocalDate.now(), result);
                LOG.info("SectorDerivedService: stored {} derived concept sectors", result.size());
                return result.size();
            }
        } catch (Exception e) {
            LOG.warn("SectorDerivedService failed: {}", e.getMessage());
        }
        return 0;
    }

    /**
     * Derive concept sector performance from available stock data.
     */
    public List<SectorEntry> derive() {
        // 1. Get stocks from watchlist (more may be enriched over time)
        Set<String> stocks = new LinkedHashSet<>();
        for (var market : new Market[]{Market.CN, Market.US, Market.HK}) {
            stocks.addAll(watchlistStore.load(market));
        }
        if (stocks.isEmpty()) return List.of();

        // 2. Enrich any stocks not yet in cache
        for (String code : stocks) {
            try { enricher.enrich(StockIdentity.of(code, Market.detect(code))); }
            catch (Exception e) { LOG.debug("Enrich skipped for {}: {}", code, e.getMessage()); }
        }

        // 3. Build concept → stocks mapping from enricher cache
        Map<String, List<String>> conceptToStocks = new LinkedHashMap<>();
        for (String code : stocks) {
            var info = enricher.peekCache(code);
            if (info == null || info.conceptTags().isEmpty()) continue;
            for (String tag : info.conceptTags()) {
                conceptToStocks.computeIfAbsent(tag, k -> new ArrayList<>()).add(code);
            }
        }
        if (conceptToStocks.isEmpty()) return List.of();

        // 4. Get live prices for all stocks via Tencent
        Map<String, Double> stockChanges = fetchTencentQuotes(new ArrayList<>(stocks));

        // 5. Compute average change% per concept (at least 2 stocks per concept for reliability)
        var results = new ArrayList<SectorEntry>();
        for (var entry : conceptToStocks.entrySet()) {
            String concept = entry.getKey();
            List<String> componentStocks = entry.getValue();

            if (componentStocks.size() < 2) continue; // skip single-stock concepts

            double sum = 0;
            int count = 0;
            for (String code : componentStocks) {
                Double chg = stockChanges.get(code);
                if (chg != null) { sum += chg; count++; }
            }
            if (count < 2) continue; // need at least 2 stocks with price data

            double avgChange = sum / count;
            results.add(new SectorEntry(concept, avgChange, count, ""));
        }

        // 6. Sort by absolute change descending (hottest first)
        results.sort((a, b) -> Double.compare(Math.abs(b.changePct()), Math.abs(a.changePct())));
        return results;
    }

    /** Fetch stock quotes via Tencent API. Returns code → change% map. */
    private Map<String, Double> fetchTencentQuotes(List<String> codes) {
        var result = new HashMap<String, Double>();
        try {
            // Batch query: max ~30 stocks per request to avoid URL length limits
            for (int i = 0; i < codes.size(); i += 30) {
                int end = Math.min(i + 30, codes.size());
                var batch = codes.subList(i, end);

                // Build Tencent query string: sh600519,sz000858,...
                var sb = new StringBuilder();
                for (String code : batch) {
                    if (sb.length() > 0) sb.append(",");
                    if (code.startsWith("6") || code.startsWith("9") || code.startsWith("688"))
                        sb.append("sh");
                    else
                        sb.append("sz");
                    sb.append(code);
                }

                var req = HttpRequest.newBuilder()
                    .uri(URI.create("http://qt.gtimg.cn/q=" + sb))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", DataUtils.UA)
                    .GET().build();

                var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                // Tencent returns GBK-encoded data
                String body = new String(resp.body().getBytes(StandardCharsets.ISO_8859_1), "GBK");

                // Parse response: v_sh600519="1~贵州茅台~...~...~...~...~...~...~change_pct"
                for (String line : body.split(";")) {
                    if (!line.contains("~")) continue;
                    int eq = line.indexOf("=\"");
                    if (eq < 0) continue;
                    String value = line.substring(eq + 2);
                    if (value.endsWith("\"")) value = value.substring(0, value.length() - 1);
                    String[] parts = value.split("~");
                    if (parts.length < 33) continue;
                    String code = parts.length > 2 ? parts[2] : "";
                    String changeStr = parts[32];
                    if (code.isBlank() || changeStr.isBlank()) continue;
                    try {
                        result.put(code, Double.parseDouble(changeStr));
                    } catch (NumberFormatException ignored) {}
                }
            }
        } catch (Exception e) {
            LOG.warn("Tencent quote fetch failed: {}", e.getMessage());
        }
        return result;
    }
}
