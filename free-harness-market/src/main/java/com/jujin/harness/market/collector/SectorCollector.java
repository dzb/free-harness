package com.jujin.harness.market.collector;
import com.jujin.harness.market.cache.SectorCache;

import com.jujin.harness.market.client.SignalDataClient;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.cache.SectorCache.SectorEntry;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.jujin.harness.market.store.KlineStore;

/**
 * Collects daily sector/industry performance snapshots for trend analysis.
 *
 * <p>Uses {@link DataFeed} for industry data acquisition — same multi-source,
 * health-aware routing as all other data topics. Concept block rankings
 * fetched directly (market-wide data, not per-stock).
 */
public final class SectorCollector {

    private static final Logger LOG = LoggerFactory.getLogger(SectorCollector.class);

    /** 概念板块接口可用 host 轮换表 — push2 网络不通时回退 push2delay（同接口延迟行情）。 */
    private static final String[] CONCEPT_HOSTS = {
        "https://push2.eastmoney.com",
        "https://push2delay.eastmoney.com",
    };

    private final SectorCache cache;
    private final DataFeed dataFeed;
    private final SignalDataClient signalClient;
    private final com.jujin.harness.market.http.AgentHttpClient httpRequester;

    @com.jujin.freeway.ioc.annotation.Inject
    public SectorCollector(SectorCache cache, DataFeed dataFeed, SignalDataClient signalClient,
                           com.jujin.harness.market.http.AgentHttpClient httpRequester) {
        this.cache = Objects.requireNonNull(cache, "cache");
        this.dataFeed = Objects.requireNonNull(dataFeed, "dataFeed");
        this.signalClient = Objects.requireNonNull(signalClient, "signalClient");
        this.httpRequester = Objects.requireNonNull(httpRequester, "httpRequester");
    }

    /** Collect today's sector data from all available sources. */
    public int collectAll() {
        LocalDate today = LocalDate.now();
        int total = 0;
        total += collectIndustry(today);
        total += collectConcepts(today);
        LOG.info("SectorCollector: collected {} sector entries total", total);
        return total;
    }

    /** Collect industry ranking via DataFeed + fallback. */
    private int collectIndustry(LocalDate today) {
        try {
            var ranks = fetchWithRetry(() -> signalClient.fetchIndustryRanking(), "eastmoney industry");
            if (!ranks.isEmpty()) {
                var entries = ranks.stream()
                    .map(r -> new SectorEntry(
                        r.name(), r.changePct() != null ? r.changePct().doubleValue() : 0.0,
                        r.stockCount(), r.leadingStock()))
                    .toList();
                cache.append("eastmoney", "industry", today, entries);
                LOG.info("SectorCollector: {} eastmoney industry sectors", entries.size());
                return entries.size();
            }
        } catch (Exception e) {
            LOG.warn("SectorCollector: eastmoney industry failed after retries: {}", e.getMessage());
        }
        return 0;
    }

    /** Collect concept block ranking. */
    private int collectConcepts(LocalDate today) {
        try {
            var concepts = fetchWithRetry(() -> fetchHotConcepts(), "eastmoney concepts");
            if (!concepts.isEmpty()) {
                cache.append("eastmoney", "concept", today, concepts);
                LOG.info("SectorCollector: {} eastmoney concept sectors", concepts.size());
                return concepts.size();
            }
        } catch (Exception e) {
            LOG.warn("SectorCollector: eastmoney concepts failed after retries: {}", e.getMessage());
        }
        return 0;
    }

    private List<SectorEntry> fetchHotConcepts() throws IOException, InterruptedException {
        // push2.eastmoney.com 有时整段网络不通（连接建立后 TLS 中断/无字节），
        // push2delay 为同接口延迟行情 — 按序轮换兜底。
        IOException last = null;
        for (String host : CONCEPT_HOSTS) {
            try {
                String url = host + "/api/qt/clist/get"
                    + "?pn=1&pz=30&po=1&np=1&fltt=2&invt=2&fid=f3"
                    + "&fs=m:90+t:3&fields=f2,f3,f4,f12,f14,f15,f16,f17,f124,f128";
                var req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", DataUtils.UA)
                    .header("Referer", "https://quote.eastmoney.com/")
                    .header("Accept", "application/json, text/plain, */*")
                    .GET().build();
                var resp = httpRequester.send(req,
                    java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
                if (resp.statusCode() == 200) {
                    var list = parseConceptList(JsonUtils.parseObject(resp.body()));
                    if (!list.isEmpty()) return list;
                }
            } catch (IOException e) {
                last = e;
                LOG.debug("SectorCollector: concept host {} failed: {}", host, e.getMessage());
            }
        }
        throw last != null ? last : new IOException("no concept host responded");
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
                item.getString("f14"), f3 != null ? f3 / 100.0 : 0.0,
                item.getInt("f124") != null ? item.getInt("f124") : 0,
                item.getString("f128")));
        }
        return list;
    }

    private static <T> T fetchWithRetry(java.util.concurrent.Callable<T> callable, String label) throws Exception {
        Exception last = null;
        for (int i = 0; i < 3; i++) {
            try {
                T result = callable.call();
                if (result instanceof List<?> l && l.isEmpty()) {
                    if (i < 2) { Thread.sleep(1000); continue; }
                }
                return result;
            } catch (Exception e) {
                last = e;
                LOG.warn("SectorCollector: {} attempt {}/3 failed: {}", label, i + 1, e.getMessage());
                if (i < 2) Thread.sleep(1000);
            }
        }
        throw last;
    }

    public void collectForStock(String code) {
        try {
            var blocks = signalClient.fetchConceptBlocks(code);
            if (!blocks.isEmpty()) {
                var entries = blocks.stream()
                    .map(b -> new SectorEntry(
                        b.name(), b.changePct() != null ? b.changePct().doubleValue() : 0.0,
                        b.stockCount(), b.leadingStock()))
                    .toList();
                cache.append("eastmoney", "concept", LocalDate.now(), entries);
            }
        } catch (Exception e) {
            LOG.debug("SectorCollector: skip per-stock concept for {}: {}", code, e.getMessage());
        }
    }
}
