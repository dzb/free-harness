package com.jujin.harness.market.collector;
import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.market.cache.SectorCache.SectorEntry;

import com.jujin.harness.market.client.SignalDataClient;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.health.SourceHealth;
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

/**
 * Collects daily sector/industry performance snapshots for trend analysis.
 *
 * <p>Uses {@link DataFeed} for industry data acquisition — same multi-source,
 * health-aware routing as all other data topics. Concept block rankings
 * fetched directly (market-wide data, not per-stock).
 */
public final class SectorCollector {

    private static final Logger LOG = LoggerFactory.getLogger(SectorCollector.class);

    /** 东财 host 轮换表 — 单一真源在 {@link com.jujin.harness.market.client.EmHttp#HOSTS}。 */
    private static final String[] CONCEPT_HOSTS = com.jujin.harness.market.client.EmHttp.HOSTS;

    /**
     * 健康台账 op —— 行业（{@code fs=m:90+t:2}）与概念（{@code t:3}）**分别**记。
     *
     * <p>2026-11-21 本机实测：{@code push2[delay]/api/qt/clist/get?fs=m:90+t:2} 稳定被
     * 重置（curl exit 56，3/3 复现），而 {@code t:3} 正常 —— 一个接口被封不该把另一个判死。
     * source 仍为 {@code eastmoney}（同 push2 子域封禁窗口 6h→12h→24h 由台账自动顺延）。
     */
    private static final String OP_SECTOR_INDUSTRY = "sector_industry";
    private static final String OP_SECTOR_CONCEPT = "sector_concept";

    /** 东财拉取重试次数 / 失败退避（保持既有 3 次 + 1s）。 */
    private static final int FETCH_ATTEMPTS = 3;
    private static final long FETCH_BACKOFF_MS = 1000L;

    private final SectorCache cache;
    private final DataFeed dataFeed;
    private final SignalDataClient signalClient;
    private final com.jujin.harness.market.http.HttpClientFacade httpRequester;

    @com.jujin.freeway.ioc.annotation.Inject
    public SectorCollector(SectorCache cache, DataFeed dataFeed, SignalDataClient signalClient,
                           com.jujin.harness.market.http.HttpClientFacade httpRequester) {
        this.cache = Objects.requireNonNull(cache, "cache");
        this.dataFeed = Objects.requireNonNull(dataFeed, "dataFeed");
        this.signalClient = Objects.requireNonNull(signalClient, "signalClient");
        this.httpRequester = Objects.requireNonNull(httpRequester, "httpRequester");
    }

    /** Collect today's sector data from all available sources. */
    public int collectAll() {
        LocalDate today = com.jujin.harness.market.TimeUtils.nowCn();
        int total = 0;
        total += collectIndustry(today);
        total += collectConcepts(today);
        LOG.info("SectorCollector: collected {} sector entries total", total);
        return total;
    }

    /**
     * Collect industry ranking via DataFeed + fallback.
     *
     * <p>先查健康台账：{@code sector_industry} 处于封禁/恢复窗口内就整段跳过（本机该接口
     * 稳定被重置，每天硬撞 3 次只是白刷 WARN）。失败次数按尝试逐次记账 —— 连 3 次失败
     * 即判不可用，按东财长窗口（6h→12h→24h）冷却，到期自动重探。
     */
    private int collectIndustry(LocalDate today) {
        if (!SourceHealth.available("eastmoney", OP_SECTOR_INDUSTRY)) {
            LOG.info("SectorCollector: eastmoney {} 不可用（健康台账冷却中）— 本轮跳过行业板块，只收概念板块",
                OP_SECTOR_INDUSTRY);
            LOG.info("SectorCollector: 0 eastmoney industry sectors (行业源不可用，本轮跳过)");
            return 0;
        }
        // 重试/记账只包住网络调用：本地落缓存失败不得算在源头上，也不该重拉网络
        java.util.List<SignalDataClient.IndustryRank> ranks = null;
        Exception last = null;
        for (int i = 0; i < FETCH_ATTEMPTS && ranks == null; i++) {
            long start = System.nanoTime();
            try {
                var got = signalClient.fetchIndustryRanking();
                long ms = (System.nanoTime() - start) / 1_000_000L;
                if (!got.isEmpty()) {
                    SourceHealth.record("eastmoney", OP_SECTOR_INDUSTRY, true, ms, null);
                    ranks = got;
                    break;
                }
                // 非 200 / 空 diff 都表现为空列表 —— 记为失败，否则台账永远看不到这个源在坏
                SourceHealth.record("eastmoney", OP_SECTOR_INDUSTRY, false, ms, "empty ranking");
                last = new IOException("empty industry ranking");
                LOG.debug("SectorCollector: {} attempt {}/{} — 空结果",
                    OP_SECTOR_INDUSTRY, i + 1, FETCH_ATTEMPTS);
            } catch (Exception e) {
                SourceHealth.record("eastmoney", OP_SECTOR_INDUSTRY, false,
                    (System.nanoTime() - start) / 1_000_000L, e.getMessage());
                last = e;
                // 每次失败只记 DEBUG（台账已记）；最终失败时统一 WARN 一次，不再刷 3×WARN
                LOG.debug("SectorCollector: {} attempt {}/{} failed: {}",
                    OP_SECTOR_INDUSTRY, i + 1, FETCH_ATTEMPTS, e.getMessage());
            }
            if (i < FETCH_ATTEMPTS - 1 && !sleepBackoff()) break;
        }
        if (ranks == null) {
            LOG.warn("SectorCollector: eastmoney industry failed after {} attempts: {}",
                FETCH_ATTEMPTS, last != null ? last.getMessage() : "unknown");
            LOG.info("SectorCollector: 0 eastmoney industry sectors (拉取失败)");
            return 0;
        }
        var entries = ranks.stream()
            .map(r -> new SectorEntry(
                r.name(), r.changePct() != null ? r.changePct().doubleValue() : 0.0,
                r.stockCount(), r.leadingStock()))
            .toList();
        cache.append("eastmoney", "industry", today, entries);
        LOG.info("SectorCollector: {} eastmoney industry sectors", entries.size());
        return entries.size();
    }

    /**
     * Collect concept block ranking.
     *
     * <p>{@code sector_concept} 台账只做观测（供 /api/data/freshness 与运维看板），
     * 不做"不可用就跳过"的门控：概念接口本机实测正常，且空结果可能只是行情时段的
     * 正常表现 —— 拿它当封禁信号会把本可用的源判死。
     */
    private int collectConcepts(LocalDate today) {
        try {
            var concepts = fetchWithRetry(() -> fetchHotConcepts(), "eastmoney concepts",
                OP_SECTOR_CONCEPT);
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
                    + "&fs=m:90+t:3&fields=f2,f3,f4,f12,f14,f15,f16,f17,f104,f105,f128";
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

    /**
     * 解析东财 {@code clist} 概念板块响应。
     *
     * <p>口径（2026-11-23 实机核对）：{@code f3} 本身<b>已经是百分比</b>（7.74 = 7.74%），
     * 再 /100 会让全链路少 100 倍（面板显示 +0.07%）；{@code stockCount} 取上涨+下跌家数
     * {@code f104+f105} —— {@code f124} 是行情更新时间（epoch 秒），不是家数。
     */
    static List<SectorEntry> parseConceptList(JsonObject root) {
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
            int up = item.getInt("f104") != null ? item.getInt("f104") : 0;
            int down = item.getInt("f105") != null ? item.getInt("f105") : 0;
            list.add(new SectorEntry(
                item.getString("f14"), f3 != null ? f3 : 0.0,
                up + down,
                item.getString("f128")));
        }
        return list;
    }

    /** 重试包装（概念用）：每次尝试都记健康台账，失败保留逐次 WARN。 */
    private static <T> T fetchWithRetry(java.util.concurrent.Callable<T> callable, String label,
                                        String op) throws Exception {
        Exception last = null;
        for (int i = 0; i < FETCH_ATTEMPTS; i++) {
            long start = System.nanoTime();
            try {
                T result = callable.call();
                long ms = (System.nanoTime() - start) / 1_000_000L;
                boolean empty = result instanceof List<?> l && l.isEmpty();
                SourceHealth.record("eastmoney", op, !empty, ms, empty ? "empty result" : null);
                if (empty && i < FETCH_ATTEMPTS - 1) {
                    if (!sleepBackoff()) break;
                    continue;
                }
                return result;
            } catch (Exception e) {
                last = e;
                SourceHealth.record("eastmoney", op, false,
                    (System.nanoTime() - start) / 1_000_000L, e.getMessage());
                LOG.warn("SectorCollector: {} attempt {}/{} failed: {}",
                    label, i + 1, FETCH_ATTEMPTS, e.getMessage());
                if (i < FETCH_ATTEMPTS - 1 && !sleepBackoff()) break;
            }
        }
        throw last != null ? last : new IOException(label + ": empty result after retries");
    }

    /** 失败退避；被中断则恢复中断标记并返回 false（调用方停止重试）。 */
    private static boolean sleepBackoff() {
        try {
            Thread.sleep(FETCH_BACKOFF_MS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

}
