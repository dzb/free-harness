package com.jujin.agent.data;

import com.jujin.agent.data.db.FinDataStore;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Startup enrichment: fill missing ROE/margin fields in H2 fin_data
 * using Infoway API for stocks where EastMoney returned zero/null.
 *
 * <p>Runs once per boot as a RuntimeHook, after warmup. Skips if
 * INFOWAY_API_KEY is not configured.
 */
public final class InfowayDataEnricher implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(InfowayDataEnricher.class);

    private final InfowayClient infoway;
    private final FinDataStore finDataStore;

    @Inject
    public InfowayDataEnricher(InfowayClient infoway, FinDataStore finDataStore) {
        this.infoway = infoway;
        this.finDataStore = finDataStore;
    }

    @Override
    public void start(com.jujin.freeway.ioc.Container c) {
        try { enrich(); } catch (Exception e) {
            LOG.warn("Infoway enrichment failed: {}", e.getMessage());
        }
    }

    void enrich() {
        if (!infoway.isAvailable()) {
            LOG.info("InfowayDataEnricher: no API key, skipping");
            return;
        }
        int patched = 0;
        int errors = 0;
        var codes = finDataStore.codesWithMissingRoe();
        LOG.info("InfowayDataEnricher: {} stocks with missing ROE, enriching...", codes.size());
        for (String code : codes) {
            try {
                Map<String, InfowayClient.StatEntry> stats;
                try {
                    stats = infoway.fetchStatistics(StockIdentity.of(code, Market.CN));
                    Thread.sleep(1000); // 1 req/s to stay under rate limit
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                catch (Exception e) { errors++; continue; }
                if (stats.isEmpty()) continue;
                var patch = new LinkedHashMap<String, Double>();
                InfowayClient.statValue(stats, "roe").ifPresent(v -> patch.put("roe", v));
                InfowayClient.statValue(stats, "gross_margin").ifPresent(v -> patch.put("gross_margin", v));
                InfowayClient.statValue(stats, "net_margin").ifPresent(v -> patch.put("net_margin", v));
                InfowayClient.statValue(stats, "debt_to_asset").ifPresent(v -> patch.put("debt_ratio", v));
                InfowayClient.statValue(stats, "current_ratio").ifPresent(v -> patch.put("current_ratio", v));
                if (!patch.isEmpty()) {
                    finDataStore.patchLatest(code, patch);
                    patched++;
                }
            } catch (Exception e) {
                errors++;
            }
        }
        LOG.info("InfowayDataEnricher: patched {} stocks, {} errors", patched, errors);
    }
}
