package com.jujin.harness.data.client;

import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.http.AgentHttpClient;
import com.jujin.harness.data.KLineBar;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * TickFlow 行情数据客户端 — 统一数据源，替代分散的HTTP/TCP客户端。
 *
 * <p>支持 A 股、ETF、指数、美股、港股的 K 线、基本面、资金流、标的信息。
 * 免费层无需 API Key (日K线+标的信息)，完整服务需配置 TICKFLOW_API_KEY。
 *
 * <p>API 文档: https://docs.tickflow.org
 */
public final class TickFlowClient {

    private static final Logger LOG = LoggerFactory.getLogger(TickFlowClient.class);
    private static final String BASE = "https://api.tickflow.org/v1";
    private static final ZoneId CN_ZONE = ZoneId.of("Asia/Shanghai");

    private final com.jujin.harness.data.http.AgentHttpClient http;
    private final String apiKey;

    @com.jujin.freeway.ioc.annotation.Inject
    public TickFlowClient() {
        this(key());
    }

    private static String key() {
        String k = System.getenv("TICKFLOW_API_KEY");
        if (k != null && !k.isBlank()) return k;
        k = System.getProperty("TICKFLOW_API_KEY");
        return (k != null && !k.isBlank()) ? k : null;
    }

    public TickFlowClient(String apiKey) {
        this(apiKey, com.jujin.harness.data.http.AgentHttpClient.defaultInstance());
    }

    public TickFlowClient(String apiKey, com.jujin.harness.data.http.AgentHttpClient http) {
        this.http = http;
        this.apiKey = apiKey != null && !apiKey.isBlank() ? apiKey : null;
    }

    /** 是否有 API Key（免费层不需要 key 也能获取日K线） */
    public boolean hasApiKey() { return apiKey != null; }

    // ═══════════════════════════════════════════════════════════════
    // K 线 (免费层可用)
    // ═══════════════════════════════════════════════════════════════

    /**
     * 获取日K线。
     * @param symbol "000905.SH" (中证500), "600519.SH" (茅台)
     * @param count 最多10000根
     */
    public List<TickBar> klines(String symbol, int count) throws IOException {
        return klines(symbol, "1d", count);
    }

    public List<TickBar> klines(String symbol, String period, int count) throws IOException {
        var url = BASE + "/klines?symbol=" + encode(symbol)
            + "&period=" + period + "&count=" + count;
        var json = get(url);
        if (json == null) return List.of();
        return parseKlines(json);
    }

    private List<TickBar> parseKlines(JsonObject root) {
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        JsonArray timestamps = data.getArray("timestamp");
        JsonArray opens = data.getArray("open");
        JsonArray highs = data.getArray("high");
        JsonArray lows = data.getArray("low");
        JsonArray closes = data.getArray("close");
        JsonArray volumes = data.getArray("volume");
        if (timestamps == null || timestamps.size() == 0) return List.of();

        var bars = new ArrayList<TickBar>(timestamps.size());
        for (int i = 0; i < timestamps.size(); i++) {
            Long ts = timestamps.getLong(i);
            if (ts == null) continue;
            bars.add(new TickBar(
                Instant.ofEpochMilli(ts).atZone(CN_ZONE).toLocalDate(),
                bd(opens, i), bd(highs, i), bd(lows, i), bd(closes, i),
                lng(volumes, i)));
        }
        return bars;
    }

    // ═══════════════════════════════════════════════════════════════
    // 实时行情 (免费层可用)
    // ═══════════════════════════════════════════════════════════════

    /** 获取实时行情。symbol = "600519.SH" */
    public com.jujin.freeway.commons.json.JsonObject quote(String symbol) throws IOException {
        var url = BASE + "/quotes?symbols=" + encode(symbol);
        var json = get(url);
        if (json == null) return null;
        var data = json.getArray("data");
        return data != null && data.size() > 0 ? data.getObject(0) : null;
    }

    // ═══════════════════════════════════════════════════════════════
    // 标的信息 (免费层可用)
    // ═══════════════════════════════════════════════════════════════

    /** 获取单只标的详情。symbol = "600519.SH" */
    public JsonObject instrument(String symbol) throws IOException {
        var url = BASE + "/instruments?symbol=" + encode(symbol);
        var json = get(url);
        if (json == null) return null;
        JsonArray data = json.getArray("data");
        return data != null && data.size() > 0 ? data.getObject(0) : null;
    }

    /** 批量获取标的信息。 */
    public List<JsonObject> instruments(List<String> symbols) throws IOException {
        var url = BASE + "/instruments?symbols=" + encode(String.join(",", symbols));
        var json = get(url);
        if (json == null) return List.of();
        JsonArray data = json.getArray("data");
        if (data == null) return List.of();
        var result = new ArrayList<JsonObject>(data.size());
        for (int i = 0; i < data.size(); i++) {
            var obj = data.getObject(i);
            if (obj != null) result.add(obj);
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private JsonObject get(String url) throws IOException {
        return get(url, 2);
    }

    private JsonObject get(String url, int retries) throws IOException {
        try {
            var builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("User-Agent", DataUtils.UA);
            if (apiKey != null) builder.header("X-API-Key", apiKey);
            var resp = http.send(builder.GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 429 && retries > 0) {
                long waitMs = parseRetryAfter(resp.body());
                LOG.debug("TickFlow rate limited, waiting {}ms (retries left: {})", waitMs, retries);
                if (waitMs > 0) Thread.sleep(waitMs);
                else Thread.sleep(6000); // default 6s
                return get(url, retries - 1);
            }
            if (resp.statusCode() != 200) {
                LOG.warn("TickFlow API error {}: {}", resp.statusCode(), resp.body());
                return null;
            }
            return JsonUtils.parseObject(resp.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Parse retry-after milliseconds from 429 rate-limit response body. */
    private static long parseRetryAfter(String body) {
        try {
            // "请求频率超限 (10/min)，请 13687ms 后重试"
            int i = body.indexOf("请 ");
            if (i < 0) return 0;
            int j = body.indexOf("ms", i);
            if (j < 0) return 0;
            return Long.parseLong(body.substring(i + 2, j).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static BigDecimal bd(JsonArray arr, int i) {
        if (arr == null || i >= arr.size()) return BigDecimal.ZERO;
        Object v = arr.get(i);
        if (v instanceof Number) return BigDecimal.valueOf(((Number) v).doubleValue());
        return BigDecimal.ZERO;
    }

    private static long lng(JsonArray arr, int i) {
        if (arr == null || i >= arr.size()) return 0L;
        Object v = arr.get(i);
        if (v instanceof Number) return ((Number) v).longValue();
        return 0L;
    }

    /** 单根 K 线。 */
    public record TickBar(LocalDate date, BigDecimal open, BigDecimal high,
                          BigDecimal low, BigDecimal close, long volume,
                          BigDecimal amount) implements KLineBar {
        public TickBar(LocalDate date, BigDecimal open, BigDecimal high,
                        BigDecimal low, BigDecimal close, long volume) {
            this(date, open, high, low, close, volume, BigDecimal.ZERO);
        }

        @Override public BigDecimal amount() {
            return amount != null && amount.compareTo(BigDecimal.ZERO) > 0
                ? amount : BigDecimal.valueOf(close.doubleValue() * volume);
        }
    }
}
