package com.jujin.agent.data;

import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.SectorCache;
import com.jujin.agent.data.db.SectorCache.SectorEntry;
import com.jujin.agent.data.StockIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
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
    private final HttpGateway http;
    private final StockInfoIndex stockInfoIndex;
    private final KlineStore klineStore;

    public SectorDerivedService(StockInfoEnricher enricher, WatchlistStore watchlistStore,
                                SectorCache sectorCache, HttpGateway http,
                                StockInfoIndex stockInfoIndex, KlineStore klineStore) {
        this.enricher = enricher;
        this.watchlistStore = watchlistStore;
        this.sectorCache = sectorCache;
        this.http = http;
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
    }

    /**
     * Derive today's concept sector performance from watchlist stock prices.
     * @return number of concept entries stored
     */
    public int deriveAndStore() {
        int total = 0;
        try {
            var concepts = derive("concept");
            if (!concepts.isEmpty()) {
                sectorCache.append("derived", "concept", LocalDate.now(), concepts);
                total += concepts.size();
                LOG.info("SectorDerivedService: stored {} derived concept sectors", concepts.size());
            }
            var industries = derive("industry");
            if (!industries.isEmpty()) {
                sectorCache.append("derived", "industry", LocalDate.now(), industries);
                total += industries.size();
                LOG.info("SectorDerivedService: stored {} derived industry sectors", industries.size());
            }
        } catch (Exception e) {
            LOG.warn("SectorDerivedService failed: {}", e.getMessage());
        }
        return total;
    }

    /**
     * Derive concept sector performance from available stock data.
     */
    public List<SectorEntry> derive(String mode) {
        // 1. 用全量 CN 股票
        var allCodes = stockInfoIndex.allCnCodes();
        if (allCodes.isEmpty()) return List.of();

        // 2. Build sector → stocks mapping
        Map<String, List<String>> sectorToStocks = new LinkedHashMap<>();
        for (String code : allCodes) {
            var info = enricher.peekCache(code);
            if (info == null) continue;
            List<String> tags;
            if ("industry".equals(mode)) {
                String ind = info.industry();
                tags = ind != null && !ind.isBlank() ? List.of(ind) : List.of();
            } else {
                tags = info.conceptTags();
            }
            if (tags.isEmpty()) continue;
            for (String tag : tags) {
                sectorToStocks.computeIfAbsent(tag, k -> new ArrayList<>()).add(code);
            }
        }
        if (sectorToStocks.isEmpty()) return List.of();

        // 3. 从 KlineStore 计算每只股票的当日涨跌幅 (本地瞬时,覆盖全量)
        Map<String, Double> stockChanges = new HashMap<>();
        for (String code : allCodes) {
            try {
                var bars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
                    LocalDate.now().minusDays(5), LocalDate.now());
                if (bars != null && bars.size() >= 2) {
                    double today = bars.get(bars.size()-1).close().doubleValue();
                    double yesterday = bars.get(bars.size()-2).close().doubleValue();
                    if (yesterday > 0) stockChanges.put(code, (today - yesterday) / yesterday);
                }
            } catch (Exception ignored) {}
        }

        // 5. Compute average change% per concept (at least 2 stocks per concept for reliability)
        var results = new ArrayList<SectorEntry>();
        for (var entry : sectorToStocks.entrySet()) {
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

                var resp = http.send(req);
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
