package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.SignalDataClient;
import com.jujin.agent.data.db.SectorCache.SectorEntry;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Collects daily sector/industry performance snapshots for trend analysis.
 *
 * <p>Fetches sector data from multiple sources (East Money, 同花顺 Fuyao)
 * and persists to {@link SectorCache} for later heat and continuity analysis.
 *
 * <p>Should be scheduled to run daily after market close alongside DataCollector.
 */
public final class SectorCollector {

    private static final Logger LOG = LoggerFactory.getLogger(SectorCollector.class);

    private final SectorCache cache;
    private final SignalDataClient signalClient;

    @com.jujin.freeway.ioc.annotation.Inject
    public SectorCollector(SectorCache cache, SignalDataClient signalClient) {
        this.cache = Objects.requireNonNull(cache, "cache");
        this.signalClient = Objects.requireNonNull(signalClient, "signalClient");
    }

    /** Collect today's sector data from all available sources. */
    public int collectAll() {
        LocalDate today = LocalDate.now();
        int total = 0;

        // 1. East Money industry ranking (申万行业)
        try {
            var ranks = signalClient.fetchIndustryRanking();
            if (!ranks.isEmpty()) {
                var entries = ranks.stream()
                    .map(r -> new SectorEntry(
                        r.name(),
                        r.changePct() != null ? r.changePct().doubleValue() : 0.0,
                        r.stockCount(),
                        r.leadingStock()))
                    .toList();
                cache.append("eastmoney", "industry", today, entries);
                total += entries.size();
                LOG.info("SectorCollector: {} eastmoney industry sectors", entries.size());
            }
        } catch (Exception e) {
            LOG.warn("SectorCollector: eastmoney industry failed: {}", e.getMessage());
        }

        // 2. East Money concept blocks (top concepts by heat)
        // We fetch via the well-known concept ranking endpoint
        try {
            var concepts = fetchHotConcepts();
            if (!concepts.isEmpty()) {
                cache.append("eastmoney", "concept", today, concepts);
                total += concepts.size();
                LOG.info("SectorCollector: {} eastmoney concept sectors", concepts.size());
            }
        } catch (Exception e) {
            LOG.warn("SectorCollector: eastmoney concepts failed: {}", e.getMessage());
        }

        LOG.info("SectorCollector: collected {} sector entries total", total);
        return total;
    }

    /**
     * Fetch hot concept sector rankings from East Money.
     * Uses the same push2 API pattern as industry ranking but for concept blocks.
     */
    private List<SectorEntry> fetchHotConcepts() throws IOException, InterruptedException {
        String url = "https://push2his.eastmoney.com/api/qt/clist/get"
            + "?pn=1&pz=30&po=1&np=1&fltt=2&invt=2&fid=f3"
            + "&fs=m:90+t:3"  // concept blocks
            + "&fields=f2,f3,f4,f12,f14,f15,f16,f17,f124,f128";
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://quote.eastmoney.com/")
            .GET().build();
        var resp = DataUtils.HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) return List.of();
        return parseConceptList(JsonUtils.parseObject(resp.body()));
    }

    private List<SectorEntry> parseConceptList(JsonObject root) {
        if (root == null) return List.of();
        var data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (diff == null) return List.of();
        var arr = diff instanceof JsonArray a ? a : null;
        if (arr == null) return List.of();
        var list = new ArrayList<SectorEntry>();
        for (int i = 0; i < arr.size(); i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            Double f3 = item.getDouble("f3");
            list.add(new SectorEntry(
                item.getString("f14"),                                       // name
                f3 != null ? f3 / 100.0 : 0.0,                              // changePct
                item.getInt("f124") != null ? item.getInt("f124") : 0,       // stockCount
                item.getString("f128")                                       // leader
            ));
        }
        return list;
    }

    /** Collect sectors for a single stock's concept tags. */
    public void collectForStock(String code) {
        // East Money concept blocks for this stock
        try {
            var blocks = signalClient.fetchConceptBlocks(code);
            if (!blocks.isEmpty()) {
                var entries = blocks.stream()
                    .map(b -> new SectorEntry(
                        b.name(),
                        b.changePct() != null ? b.changePct().doubleValue() : 0.0,
                        b.stockCount(),
                        b.leadingStock()))
                    .toList();
                cache.append("eastmoney", "concept", LocalDate.now(), entries);
            }
        } catch (Exception e) {
            LOG.debug("SectorCollector: skip per-stock concept for {}: {}", code, e.getMessage());
        }
    }
}
