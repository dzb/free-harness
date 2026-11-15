package com.jujin.harness.market.client;

import com.jujin.harness.market.http.AgentHttpClient;
import com.jujin.harness.market.spi.RateLimitedException;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 同花顺金融数据服务 (hithink-finance) HTTP 客户端 — 官方 A 股数据源。
 *
 * <p>统一 REST 门面 {@link AgentHttpClient}，全局限流 {@link HiThinkRateLimiter}。
 * API Key 解析顺序：系统属性 → 环境变量 {@code HITHINK_FINANCE_API_KEY} →
 * config.json {@code hithink.apiKey}。无 Key 时 {@link #enabled()} 为 false，
 * 上层适配器直接跳过（与 DataFeed 健康路由兼容）。
 *
 * <p><b>429 感知</b>：服务端限流（HTTP 429 / body {@code code=429|4001}）时
 * 限流器间隔自适应翻倍 + 指数退避重试（2s/4s/8s，最多 3 次，官方方针），
 * 重试仍限流抛 {@link RateLimitedException} — DataFeed 据此不将其计入熔断计数，
 * 避免概率性限流误熔断 hithink；真正的源故障（5xx/网络错）才触发熔断降级东财。
 *
 * <p>契约来源：{@code docs/api/}（上游 https://fuyao.aicubes.cn/llms-full.txt）。
 */
public final class HiThinkClient {

    private static final Logger LOG = LoggerFactory.getLogger(HiThinkClient.class);

    public static final String BASE_URL = "https://fuyao.aicubes.cn";

    /** 429 指数退避基数 — 2s/4s/8s 三次重试（官方方针：限流指数退避最多重试 3 次）。 */
    private static final long RATE_LIMIT_BACKOFF_MS = 2_000;
    private static final int RATE_LIMIT_MAX_RETRIES = 3;

    private final AgentHttpClient http;
    private final String apiKey;

    @Inject
    public HiThinkClient(AgentHttpClient http, @Symbol("${hithink.apiKey:}") String apiKey) {
        this.http = http;
        this.apiKey = resolveKey(apiKey);
        if (this.apiKey == null) {
            LOG.warn("HiThinkClient: no API key (hithink.apiKey / HITHINK_FINANCE_API_KEY) — hithink data source disabled");
        }
    }

    /** 解析 API Key：系统属性 → 环境变量 → config.json。 */
    static String resolveKey(String configKey) {
        for (String k : new String[] {
            System.getProperty("HITHINK_FINANCE_API_KEY"),
            System.getenv("HITHINK_FINANCE_API_KEY"),
            configKey}) {
            if (k != null && !k.isBlank()) return k.trim();
        }
        return null;
    }

    /** Key 已配置才可用。 */
    public boolean enabled() {
        return apiKey != null;
    }

    // ═══════════════════════════════════════════════════════════════
    // 统一请求入口
    // ═══════════════════════════════════════════════════════════════

    /**
     * 统一 GET 入口 — 429 感知。
     *
     * <p>服务端限流（HTTP 429 或 body {@code code=429/4001}）时：
     * 限流器间隔翻倍（{@link HiThinkRateLimiter#onRateLimited()}）+
     * 指数退避重试（2s/4s/8s，最多 3 次，官方方针）；重试仍限流抛出
     * {@link RateLimitedException} — 上层 DataFeed 据此不把它计入熔断计数，
     * 避免概率性限流误熔断。非限流错误（HTTP 状态/业务 code）直接抛出
     * {@link IOException}（计入熔断）。
     */
    private JsonObject getJson(String pathAndQuery) throws IOException, InterruptedException {
        if (apiKey == null) {
            throw new IOException("hithink: API key not configured (hithink.apiKey / HITHINK_FINANCE_API_KEY)");
        }
        for (int attempt = 0; ; attempt++) {
            HiThinkRateLimiter.INSTANCE.acquire();
            var req = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + pathAndQuery))
                .timeout(Duration.ofSeconds(15))
                .header("X-api-key", apiKey)
                .GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            int status = resp.statusCode();
            if (status == 429 || isRateLimitedBody(resp.body())) {
                HiThinkRateLimiter.INSTANCE.onRateLimited();
                if (attempt >= RATE_LIMIT_MAX_RETRIES) {
                    throw new RateLimitedException("hithink: request limit exceeded after "
                        + (RATE_LIMIT_MAX_RETRIES + 1) + " attempts: " + pathAndQuery);
                }
                long backoff = RATE_LIMIT_BACKOFF_MS * (1L << attempt);
                LOG.debug("hithink 429 (attempt {}/{}), backing off {}ms: {}",
                    attempt + 1, RATE_LIMIT_MAX_RETRIES + 1, backoff, pathAndQuery);
                Thread.sleep(backoff);
                continue;
            }
            HiThinkRateLimiter.INSTANCE.onSuccess();
            if (status != 200) {
                throw new IOException("hithink: HTTP " + status + " for " + pathAndQuery);
            }
            JsonObject root = JsonUtils.parseObject(resp.body());
            int code = root != null && root.getInt("code") != null ? root.getInt("code") : -1;
            if (code != 0) {
                String msg = root != null ? root.getString("message") : null;
                throw new IOException("hithink: code=" + code + " msg=" + msg + " for " + pathAndQuery);
            }
            return root;
        }
    }

    /**
     * 解包 {@code root.data.item[]} → 映射列表（同花顺全部列表接口的统一形状）。
     * 空 root/data/item 返回空列表；item 内 null 元素跳过。新代码优先用它，
     * 存量调用点可逐步迁移（机械替换曾误伤多行构造，故不批量改）。
     */
    private static <T> java.util.List<T> items(JsonObject root,
                                               java.util.function.Function<JsonObject, T> mapper) {
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray arr = data != null ? data.getArray("item") : null;
        if (arr == null || arr.isEmpty()) return List.of();
        var out = new ArrayList<T>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            JsonObject it = arr.getObject(i);
            if (it == null) continue;
            out.add(mapper.apply(it));
        }
        return out;
    }

    /** body 层限流判定：HTTP 200 但业务 code=429/4001（服务端频率超限）。 */
    private static boolean isRateLimitedBody(String body) {
        if (body == null || body.isBlank()) return false;
        try {
            JsonObject root = JsonUtils.parseObject(body);
            Integer code = root != null ? root.getInt("code") : null;
            return code != null && (code == 429 || code == 4001);
        } catch (Exception e) {
            return false;
        }
    }

    private static String thsCode(String code) {
        // 6 位纯代码 → thscode（前缀判定收敛到 TickerNormalizer，含 920/43 北交所段）；
        // 已带后缀原样返回
        if (code != null && code.length() == 6 && code.chars().allMatch(Character::isDigit)) {
            return code + "." + com.jujin.harness.market.TickerNormalizer
                .marketPrefix(code).toUpperCase(java.util.Locale.ROOT);
        }
        return code;
    }

    // ═══════════════════════════════════════════════════════════════
    // 估值快照（批量 ≤100）
    // ═══════════════════════════════════════════════════════════════

    public record ValuationEntry(String thscode, String ticker, String name,
                                 Double peTtm, Double peMrq, Double pbMrq,
                                 Double psTtm, Double pcfTtm) {}

    public List<ValuationEntry> valuations(List<String> codes)
            throws IOException, InterruptedException {
        if (codes == null || codes.isEmpty()) return List.of();
        String joined = String.join(",", codes.stream().map(HiThinkClient::thsCode).toList());
        JsonObject root = getJson("/api/a-share/valuations/snapshot?thscodes=" + joined);
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<ValuationEntry> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            out.add(new ValuationEntry(it.getString("thscode"), it.getString("ticker"),
                it.getString("name"), it.getDouble("pe_ttm"), it.getDouble("pe_mrq"),
                it.getDouble("pb_mrq"), it.getDouble("ps_ttm"), it.getDouble("pcf_ttm")));
        }
        return out;
    }

    /** 单只估值 — 适配器逐股场景。 */
    public ValuationEntry valuation(String code) throws IOException, InterruptedException {
        List<ValuationEntry> list = valuations(List.of(code));
        return list.isEmpty() ? null : list.get(0);
    }

    // ═══════════════════════════════════════════════════════════════
    // 公司行动 / 复权因子事件流
    // ═══════════════════════════════════════════════════════════════

    /** 复权因子事件（现金分红 / 送股；配股字段官方当前不返回）。 */
    public record CorporateAction(LocalDate exDate, Double dividendPerShare,
                                  Double perShareBonus) {}

    /**
     * 单股复权因子事件流（官方 corporate-actions，ex_date 降序返回）。
     *
     * <p>V2 复权因子主源（见 {@code docs/data-layer-v2.md} §4）：事件流入库后，
     * 配合原始日线本地计算前复权/后复权，不再依赖源的前复权行为。
     */
    public List<CorporateAction> corporateActions(String code)
            throws IOException, InterruptedException {
        JsonObject root = getJson("/api/a-share/corporate-actions/adjustment-factors?thscode=" + thsCode(code));
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<CorporateAction> out = new ArrayList<>(items.size());
        ZoneId sh = ZoneId.of("Asia/Shanghai");
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            Long ms = it.getLong("ex_date_ms");
            if (ms == null) continue;
            out.add(new CorporateAction(
                Instant.ofEpochMilli(ms).atZone(sh).toLocalDate(),
                it.getDouble("dividend_per_share"),
                it.getDouble("per_share_bonus")));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════
    // 行情快照 / 历史 K 线（CN 替补源）
    // ═══════════════════════════════════════════════════════════════

    public record PriceSnapshot(String thscode, String ticker, Double lastPrice,
                                Double changePct, Double openPrice, Double highPrice,
                                Double lowPrice, Double prevPrice, Double volume,
                                Double turnover) {}

    /** 单只/多只 A 股最新行情快照（CN QUOTE 替补源）。 */
    public List<PriceSnapshot> pricesSnapshot(List<String> codes)
            throws IOException, InterruptedException {
        if (codes == null || codes.isEmpty()) return List.of();
        String joined = String.join(",", codes.stream().map(HiThinkClient::thsCode).toList());
        JsonObject root = getJson("/api/a-share/prices/snapshot?thscodes=" + joined);
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<PriceSnapshot> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            out.add(new PriceSnapshot(it.getString("thscode"), it.getString("ticker"),
                it.getDouble("last_price"), it.getDouble("price_change_ratio_pct"),
                it.getDouble("open_price"), it.getDouble("high_price"),
                it.getDouble("low_price"), it.getDouble("prev_price"),
                it.getDouble("volume"), it.getDouble("turnover")));
        }
        return out;
    }

    public record HistoricalBar(LocalDate date, Double open, Double high, Double low,
                                Double close, Double volume, Double turnover) {}

    /**
     * 单只 A 股历史日 K（官方前复权/后复权/不复权，窗口 ≤10 年）。
     * V2 CN KLINE 读取替补源 — 腾讯封禁/本地库缺数据时兜底。
     */
    public List<HistoricalBar> historical(String code, LocalDate from, LocalDate to,
                                          String adjust) throws IOException, InterruptedException {
        long startMs = from.atStartOfDay(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        long endMs = to.atStartOfDay(java.time.ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        String adj = adjust == null || adjust.isBlank() ? "forward" : adjust;
        JsonObject root = getJson("/api/a-share/prices/historical?thscode=" + thsCode(code)
            + "&interval=1d&start=" + startMs + "&end=" + endMs + "&adjust=" + adj);
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        ZoneId sh = ZoneId.of("Asia/Shanghai");
        List<HistoricalBar> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            Long ms = it.getLong("date_ms");
            if (ms == null) continue;
            out.add(new HistoricalBar(
                Instant.ofEpochMilli(ms).atZone(sh).toLocalDate(),
                it.getDouble("open_price"), it.getDouble("high_price"),
                it.getDouble("low_price"), it.getDouble("close_price"),
                it.getDouble("volume"), it.getDouble("turnover")));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════
    // 涨停 / 跌停 / 炸板池
    // ═══════════════════════════════════════════════════════════════

    public record LimitPoolEntry(String thscode, String ticker, String name, String type,
                                 Double lastPrice, Double changePct, Integer boards,
                                 String reason, String time, Double sealMoney,
                                 Integer openTimes, Double turnoverRatioPct) {}

    private List<LimitPoolEntry> limitPool(String path, String type, int page, int size)
            throws IOException, InterruptedException {
        JsonObject root = getJson("/api/a-share/special-data/" + path + "?page=" + page + "&size=" + size);
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<LimitPoolEntry> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            out.add(new LimitPoolEntry(it.getString("thscode"), it.getString("ticker"),
                it.getString("name"), type, it.getDouble("last_price"),
                it.getDouble("price_change_ratio_pct"), it.getInt("continue_day_cnt"),
                it.getString("limit_up_reason"), it.getString("limit_up_time"),
                it.getDouble("seal_money"), it.getInt("open_times"),
                it.getDouble("turnover_ratio_pct")));
        }
        return out;
    }

    /** 涨停池 — 含连板数、涨停原因、封单金额。 */
    public List<LimitPoolEntry> limitUpPool(int page, int size)
            throws IOException, InterruptedException {
        return limitPool("limit-up-pool", "limit-up", page, size);
    }

    /** 跌停池。 */
    public List<LimitPoolEntry> limitDownPool(int page, int size)
            throws IOException, InterruptedException {
        return limitPool("limit-down-pool", "limit-down", page, size);
    }

    /** 炸板池 — 曾触板后开板。 */
    public List<LimitPoolEntry> limitBreakPool(int page, int size)
            throws IOException, InterruptedException {
        return limitPool("limit-break-pool", "limit-break", page, size);
    }

    // ═══════════════════════════════════════════════════════════════
    // 龙虎榜（all / org / hot_money）
    // ═══════════════════════════════════════════════════════════════

    public record DragonTigerStock(String thscode, String ticker, String name,
                                   Double changePct, Double buyValue, Double sellValue,
                                   Double netValue, Double orgNetValue, Double hotMoneyNetValue,
                                   Integer hotRank, Integer rangeDays, String limitReason) {}

    public record DragonTigerBoard(String tradeDate, String boardType,
                                   List<DragonTigerStock> stocks) {}

    public DragonTigerBoard dragonTiger(String boardType)
            throws IOException, InterruptedException {
        String bt = boardType == null || boardType.isBlank() ? "all" : boardType;
        JsonObject root = getJson("/api/a-share/special-data/dragon-tiger-list?board_type=" + bt);
        JsonObject data = root != null ? root.getObject("data") : null;
        if (data == null) return null;
        JsonArray items = data.getArray("stock_items");
        List<DragonTigerStock> stocks = new ArrayList<>();
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                JsonObject it = items.getObject(i);
                if (it == null) continue;
                stocks.add(new DragonTigerStock(it.getString("thscode"), it.getString("ticker"),
                    it.getString("name"), it.getDouble("change"), it.getDouble("buy_value"),
                    it.getDouble("sell_value"), it.getDouble("net_value"),
                    it.getDouble("org_net_value"), it.getDouble("hot_money_net_value"),
                    it.getInt("hot_rank"), it.getInt("range_days"), it.getString("limit_reason")));
            }
        }
        return new DragonTigerBoard(data.getString("trade_date"), bt, stocks);
    }

    // ═══════════════════════════════════════════════════════════════
    // 异动分析（当日快照）
    // ═══════════════════════════════════════════════════════════════

    public record AnomalyEntry(String thscode, String stockName, String tagName,
                               String analysisContent, List<String> keywords) {}

    public List<AnomalyEntry> anomalyList(String tagCodes)
            throws IOException, InterruptedException {
        String q = tagCodes == null || tagCodes.isBlank() ? "" : "?tag_codes=" + tagCodes;
        JsonObject root = getJson("/api/a-share/special-data/anomaly-analysis-list" + q);
        return parseAnomalies(root);
    }

    public List<AnomalyEntry> anomalyByStocks(List<String> codes)
            throws IOException, InterruptedException {
        String joined = String.join(",", codes.stream().map(HiThinkClient::thsCode).toList());
        JsonObject root = getJson("/api/a-share/special-data/anomaly-analysis-stock?thscodes=" + joined);
        return parseAnomalies(root);
    }

    private static List<AnomalyEntry> parseAnomalies(JsonObject root) {
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<AnomalyEntry> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            List<String> kws = new ArrayList<>();
            JsonArray kw = it.getArray("keyword_list");
            if (kw != null) {
                for (int j = 0; j < kw.size(); j++) {
                    if (kw.getString(j) != null) kws.add(kw.getString(j));
                }
            }
            out.add(new AnomalyEntry(it.getString("thscode"), it.getString("stock_name"),
                it.getString("tag_name"), it.getString("analysis_content"), kws));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════
    // 热股榜 / 飙升榜
    // ═══════════════════════════════════════════════════════════════

    public record HotStockEntry(String thscode, String ticker, String name,
                                Integer rank, Double heat, Integer rankChange,
                                String rankTrend) {}

    public List<HotStockEntry> hotStockList(String period)
            throws IOException, InterruptedException {
        String p = period == null || period.isBlank() ? "day" : period;
        JsonObject root = getJson("/api/a-share/special-data/hot-stock-list?period=" + p);
        return parseHotStocks(root);
    }

    public List<HotStockEntry> skyrocketList(String period)
            throws IOException, InterruptedException {
        String p = period == null || period.isBlank() ? "day" : period;
        JsonObject root = getJson("/api/a-share/special-data/skyrocket-list?period=" + p);
        return parseHotStocks(root);
    }

    private static List<HotStockEntry> parseHotStocks(JsonObject root) {
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<HotStockEntry> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            out.add(new HotStockEntry(it.getString("thscode"), it.getString("ticker"),
                it.getString("name"), it.getInt("rank"), it.getDouble("heat"),
                it.getInt("rank_change"), it.getString("rank_trend")));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════
    // 交易日历
    // ═══════════════════════════════════════════════════════════════

    /** 官方近一年交易日序列（Asia/Shanghai）。 */
    public List<LocalDate> tradingDays() throws IOException, InterruptedException {
        JsonObject root = getJson("/api/a-share/calendar/trading-days");
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<LocalDate> out = new ArrayList<>(items.size());
        ZoneId sh = ZoneId.of("Asia/Shanghai");
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            Long ms = it.getLong("date_ms");
            if (ms != null) out.add(Instant.ofEpochMilli(ms).atZone(sh).toLocalDate());
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════
    // 指数 / 板块目录与成分股
    // ═══════════════════════════════════════════════════════════════

    public record IndexEntry(String thscode, String name) {}

    /** 同花顺指数目录：cn_concept / region / tszs / industry。 */
    public List<IndexEntry> indexCatalog(String tag)
            throws IOException, InterruptedException {
        String t = tag == null || tag.isBlank() ? "cn_concept" : tag;
        JsonObject root = getJson("/api/a-share-index/catalog/ths-index-list?tag=" + t);
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<IndexEntry> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            out.add(new IndexEntry(it.getString("thscode"), it.getString("name")));
        }
        return out;
    }

    public record Constituent(String thscode, String ticker, String name) {}

    /** 单板块/指数成分股（当前成分）。 */
    public List<Constituent> indexConstituents(String thscode)
            throws IOException, InterruptedException {
        JsonObject root = getJson("/api/a-share-index/constituents/ths-stock-list?thscode=" + thsCode(thscode));
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<Constituent> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            out.add(new Constituent(it.getString("thscode"), it.getString("ticker"),
                it.getString("name")));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════
    // 全市场数据导出（Parquet 预签名 URL）
    // ═══════════════════════════════════════════════════════════════

    /** 全市场 10 年日K（未复权）。返回预签名下载 URL（约 5 分钟有效）。 */
    public String dailyKDumpUrl() throws IOException, InterruptedException {
        return dumpUrl("daily-k");
    }

    /** 全市场近 10 交易日日K。 */
    public String dailyK10dDumpUrl() throws IOException, InterruptedException {
        return dumpUrl("daily-k-10d");
    }

    /** 全市场复权事件（分红/送股/配股）。 */
    public String adjustmentFactorsDumpUrl() throws IOException, InterruptedException {
        return dumpUrl("adjustment-factors");
    }

    private String dumpUrl(String dumpType) throws IOException, InterruptedException {
        JsonObject root = getJson("/api/dump/market-dumps/" + dumpType + "/download-url");
        JsonObject data = root != null ? root.getObject("data") : null;
        return data != null ? data.getString("presigned_url") : null;
    }

    // ═══════════════════════════════════════════════════════════════
    // 标的检索
    // ═══════════════════════════════════════════════════════════════

    public record TickerEntry(String thscode, String ticker, String name,
                              String exchange, String assetType, String currency) {}

    /** 跨市场标的检索与消歧。 */
    public List<TickerEntry> tickerSearch(String q, int limit)
            throws IOException, InterruptedException {
        JsonObject root = getJson("/api/meta/tickers/search?q="
            + java.net.URLEncoder.encode(q, java.nio.charset.StandardCharsets.UTF_8)
            + "&limit=" + Math.min(limit, 50));
        return parseTickers(root);
    }

    private static List<TickerEntry> parseTickers(JsonObject root) {
        JsonObject data = root != null ? root.getObject("data") : null;
        JsonArray items = data != null ? data.getArray("item") : null;
        if (items == null) return List.of();
        List<TickerEntry> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            JsonObject it = items.getObject(i);
            if (it == null) continue;
            out.add(new TickerEntry(it.getString("thscode"), it.getString("ticker"),
                it.getString("name"), it.getString("exchange"), it.getString("asset_type"),
                it.getString("currency")));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════════
    // LLM 消费格式化
    // ═══════════════════════════════════════════════════════════════

    public static String formatValuation(ValuationEntry v) {
        if (v == null) return "";
        return "%s %s: PE_TTM=%s PE_MRQ=%s PB_MRQ=%s PS_TTM=%s PCF_TTM=%s".formatted(
            v.thscode(), v.name() == null ? "" : v.name(),
            n(v.peTtm()), n(v.peMrq()), n(v.pbMrq()), n(v.psTtm()), n(v.pcfTtm()));
    }

    public static String formatLimitPool(List<LimitPoolEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("同花顺官方池:\n");
        for (LimitPoolEntry e : entries) {
            sb.append("  ").append(e.name()).append('(').append(e.ticker()).append(") ")
              .append(e.type()).append(" 涨幅=").append(n(e.changePct())).append('%');
            if (e.boards() != null && e.boards() > 0) sb.append(" 连板=").append(e.boards());
            if (e.reason() != null && !e.reason().isBlank()) sb.append(" 原因=").append(e.reason());
            if (e.time() != null && !e.time().isBlank()) sb.append(" 时间=").append(e.time());
            if (e.sealMoney() != null) sb.append(" 封单=").append(e.sealMoney());
            if (e.openTimes() != null) sb.append(" 开板=").append(e.openTimes()).append("次");
            sb.append('\n');
        }
        return sb.toString();
    }

    public static String formatDragonTiger(DragonTigerBoard board) {
        if (board == null || board.stocks().isEmpty()) return "";
        StringBuilder sb = new StringBuilder("同花顺龙虎榜(")
            .append(board.boardType()).append(") ").append(board.tradeDate()).append(":\n");
        for (DragonTigerStock s : board.stocks()) {
            sb.append("  ").append(s.name()).append('(').append(s.ticker()).append(") 涨幅=")
              .append(n(s.changePct())).append("% 买=").append(n(s.buyValue()))
              .append(" 卖=").append(n(s.sellValue())).append(" 净=").append(n(s.netValue()))
              .append(" 机构净=").append(n(s.orgNetValue())).append(" 游资净=")
              .append(n(s.hotMoneyNetValue()));
            if (s.limitReason() != null && !s.limitReason().isBlank()) {
                sb.append(" 原因=").append(s.limitReason());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    public static String formatAnomalies(List<AnomalyEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("同花顺当日异动分析:\n");
        for (AnomalyEntry e : entries) {
            sb.append("  ").append(e.stockName()).append('(').append(tickerOf(e.thscode()))
              .append(") [").append(e.tagName()).append("] ").append(e.analysisContent()).append('\n');
        }
        return sb.toString();
    }

    public static String formatHotStocks(List<HotStockEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("同花顺热股榜:\n");
        for (HotStockEntry e : entries) {
            sb.append("  #").append(e.rank()).append(' ').append(e.name()).append('(')
              .append(e.ticker()).append(") 热度=").append(n(e.heat()));
            if (e.rankChange() != null) sb.append(" 排名变化=").append(e.rankChange());
            if (e.rankTrend() != null) sb.append(' ').append(e.rankTrend());
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String tickerOf(String thscode) {
        if (thscode == null) return "";
        int dot = thscode.indexOf('.');
        return dot > 0 ? thscode.substring(0, dot) : thscode;
    }

    private static String n(Double d) {
        return d == null ? "-" : String.valueOf(d);
    }
}
