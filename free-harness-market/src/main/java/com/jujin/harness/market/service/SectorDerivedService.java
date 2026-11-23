package com.jujin.harness.market.service;
import com.jujin.harness.market.cache.SectorCache.SectorEntry;

import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.Market;
import java.time.LocalDate;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
    private final SectorCache sectorCache;
    private final com.jujin.harness.market.http.HttpClientFacade http;
    private final StockInfoIndex stockInfoIndex;
    private final KLineStore klineStore;

    @com.jujin.freeway.ioc.annotation.Inject
    public SectorDerivedService(StockInfoEnricher enricher, 
                                SectorCache sectorCache, com.jujin.harness.market.http.HttpClientFacade http,
                                StockInfoIndex stockInfoIndex, KLineStore klineStore) {
        this.enricher = enricher;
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
                sectorCache.append("derived", "concept", com.jujin.harness.market.TimeUtils.nowCn(), concepts);
                total += concepts.size();
                LOG.info("SectorDerivedService: stored {} derived concept sectors", concepts.size());
            }
            var industries = derive("industry");
            if (!industries.isEmpty()) {
                sectorCache.append("derived", "industry", com.jujin.harness.market.TimeUtils.nowCn(), industries);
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

        // 3. 从 KLineStore 计算每只股票的当日涨跌幅 (本地瞬时,覆盖全量)
        Map<String, Double> stockChanges = new HashMap<>();
        for (String code : allCodes) {
            try {
                var bars = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                    com.jujin.harness.market.TimeUtils.nowCn().minusDays(5), com.jujin.harness.market.TimeUtils.nowCn());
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
            // 统一口径：缓存里的 changePct 一律是百分比（1.23 = 1.23%），与东财 f3 对齐。
            // 这里 sum/count 是小数收益率（0.0123），落库前 ×100，否则下游 heat/展示少 100 倍。
            results.add(new SectorEntry(concept, avgChange * 100.0, count, ""));
        }

        // 6. Sort by absolute change descending (hottest first)
        results.sort((a, b) -> Double.compare(Math.abs(b.changePct()), Math.abs(a.changePct())));
        return results;
    }

}
