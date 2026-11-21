package com.jujin.harness.market.client;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.KLineBar;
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

    /** 深源主请求根数（实测 1900 根到 2019-01-18）。 */
    public static final int DEEP_COUNT_PRIMARY = 2_000;
    /** 解析失败降级根数（实测 1500 稳定）。 */
    public static final int DEEP_COUNT_FALLBACK = 1_500;
    private static final int PARSE_RETRIES = 3;
    private static final long RETRY_DELAY_MS = 500L;

    /** key 缺失/无效（UNAUTHORIZED）——明确报错，不当作"无数据"。 */
    public static final class TickFlowUnauthorizedException extends IOException {
        public TickFlowUnauthorizedException(String message) { super(message); }
    }

    /** 原始 HTTP 取文本口（测试注入以模拟截断/未授权）。 */
    public interface RawFetcher {
        String fetch(String url) throws Exception;
    }

    private final com.jujin.harness.market.http.HttpClientFacade http;
    private final String apiKey;
    private volatile RawFetcher rawFetcher = this::httpGetBody;
    /** 重试间隔（测试注入 0 以加速）。 */
    private volatile long retryDelayMs = RETRY_DELAY_MS;

    @com.jujin.freeway.ioc.annotation.Inject
    public TickFlowClient(com.jujin.freeway.ioc.symbol.SymbolSource symbols) {
        this(resolveKey(symbols));
    }

    /**
     * key 解析（**绝不打印 key**）：配置（config.json 经 SymbolSource）优先 → 环境变量 → sysprop。
     * 运维把 key 写进 {@code ~/.free-harness/config.json}（600）即可，env 仅兜底。
     */
    static String resolveKey(com.jujin.freeway.ioc.symbol.SymbolSource symbols) {
        String k = null;
        try {
            k = symbols != null ? symbols.resolve("TICKFLOW_API_KEY") : null;
        } catch (Exception ignored) { }
        if (k == null || k.isBlank()) k = System.getenv("TICKFLOW_API_KEY");
        if (k == null || k.isBlank()) k = System.getProperty("TICKFLOW_API_KEY");
        if (k == null || k.isBlank()) k = configJsonKey();
        return (k != null && !k.isBlank()) ? k.trim() : null;
    }

    /** 兜底：直接读 config.json（SymbolSource 未覆盖时）。 */
    private static String configJsonKey() {
        try {
            var f = com.jujin.harness.kernel.DataLayout.configJson();
            if (!java.nio.file.Files.exists(f)) return null;
            var o = JsonUtils.parseObject(java.nio.file.Files.readString(f));
            return o != null ? o.getString("TICKFLOW_API_KEY") : null;
        } catch (Exception e) {
            return null;
        }
    }

    public TickFlowClient(String apiKey) {
        this(apiKey, com.jujin.harness.market.http.HttpClientFacade.defaultInstance());
    }

    public TickFlowClient(String apiKey, com.jujin.harness.market.http.HttpClientFacade http) {
        this.http = http;
        this.apiKey = apiKey != null && !apiKey.isBlank() ? apiKey : null;
    }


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
        return fetchBars(symbol, period, count);
    }

    /**
     * 深源取数（TicketFlow 只支持"最近 N 根"，不支持 start/end 分页）：
     * 先 count=2000，JSON 截断/坏包重试 3 次（间隔 500ms）→ 仍失败降级 count=1500 →
     * 再失败**抛错**（绝不返回空列表冒充"源端无此段"）。
     */
    public List<KLineBar> fetchDeep(String symbol) throws IOException {
        IOException last = null;
        for (int count : new int[]{DEEP_COUNT_PRIMARY, DEEP_COUNT_FALLBACK}) {
            for (int attempt = 0; attempt < PARSE_RETRIES; attempt++) {
                try {
                    return new ArrayList<KLineBar>(fetchBars(symbol, "1d", count));
                } catch (TickFlowUnauthorizedException e) {
                    throw e;   // 认证问题重试无意义
                } catch (IOException e) {
                    last = e;
                    if (attempt < PARSE_RETRIES - 1) {
                        try { Thread.sleep(Math.max(0, retryDelayMs)); }
                        catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            throw new IOException("tickflow interrupted", ie);
                        }
                    }
                }
            }
        }
        throw new IOException("tickflow klines unavailable after retries/downgrade"
            + (last != null && last.getMessage() != null ? ": " + last.getMessage() : ""));
    }

    /** 是否有 key（无 key 时服务端会回 UNAUTHORIZED，深补不应该选它）。 */
    public boolean enabled() { return apiKey != null; }

    /** 源口径声明：成交量=手（全板块，688 由 BarNormalizer ×100）、成交额=元、raw。 */
    public static com.jujin.harness.market.normalize.SourceSpec spec() {
        return com.jujin.harness.market.normalize.Sources.TICKFLOW;
    }

    /** 测试接缝：重试间隔。 */
    void setRetryDelayForTests(long ms) { this.retryDelayMs = Math.max(0, ms); }

    /** 测试接缝：替换原始 HTTP 取文本口。 */
    void setRawFetcherForTests(RawFetcher fetcher) {
        if (fetcher != null) this.rawFetcher = fetcher;
    }

    /** 单请求：拉取 + 结构校验 + 健康台账（失败留因，不输出 key）。 */
    private List<TickBar> fetchBars(String symbol, String period, int count) throws IOException {
        // adjust=none = 不复权（默认是 forward 前复权！实测 2020 年 raw 与库内 NONE 逐值一致，
        // qfq 则差一个分红缩放 —— 与 Eastmoney fqt=0 同理，必须显式指定）
        String url = BASE + "/klines?symbol=" + encode(symbol)
            + "&period=" + period + "&count=" + count + "&adjust=none";
        long start = System.nanoTime();
        try {
            String body = rawFetcher.fetch(url);
            if (body != null && isUnauthorized(body)) {
                throw new TickFlowUnauthorizedException("TickFlow UNAUTHORIZED（key 缺失或无效）");
            }
            JsonObject root;
            try {
                root = body != null ? JsonUtils.parseObject(body) : null;
            } catch (Exception e) {
                // 实测 count=1700/2000 偶尔返回截断 JSON → 交给上层重试/降级
                throw new IOException("tickflow payload truncated/bad JSON");
            }
            if (root == null) throw new IOException("tickflow empty payload");
            if (root.getObject("data") == null) {
                throw new IOException("tickflow payload missing data");
            }
            var bars = parseKLines(root);
            com.jujin.harness.market.health.SourceHealth.record("tickflow", "kline_day", true,
                (System.nanoTime() - start) / 1_000_000L, null);
            return bars;
        } catch (IOException e) {
            com.jujin.harness.market.health.SourceHealth.record("tickflow", "kline_day", false,
                (System.nanoTime() - start) / 1_000_000L, e.getMessage());
            throw e;
        } catch (Exception e) {
            com.jujin.harness.market.health.SourceHealth.record("tickflow", "kline_day", false,
                (System.nanoTime() - start) / 1_000_000L,
                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            throw new IOException("tickflow request failed: " + e.getMessage(), e);
        }
    }

    /** UNAUTHORIZED 响应（HTTP 200 + {"code":"UNAUTHORIZED"}）。 */
    static boolean isUnauthorized(String body) {
        if (body == null) return false;
        try {
            var o = JsonUtils.parseObject(body);
            if (o == null) return false;
            String code = o.getString("code");
            return code != null && "UNAUTHORIZED".equalsIgnoreCase(code.trim());
        } catch (Exception e) {
            return false;
        }
    }

    /** 原始请求（真实实现；测试可替换 {@link #rawFetcher}）。 */
    private String httpGetBody(String url) throws Exception {
        var builder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            // 实测（2026-11-21）：带 DataUtils.UA 的 Java 客户端会被 Cloudflare 发完响应头后
            // 卡住 body（curl 同 UA 正常；纯 "Mozilla/5.0" 的 Java 正常）→ TickFlow 专用简洁 UA
            .header("User-Agent", "Mozilla/5.0");
        if (apiKey != null) builder.header("X-API-Key", apiKey);
        var resp = http.sendWithTimeout(builder.GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), Duration.ofSeconds(30));
        if (resp.statusCode() != 200) {
            // 不打印响应体（可能很长；key 在 header，不会出现在这里，但保持日志克制）
            throw new IOException("tickflow HTTP " + resp.statusCode());
        }
        return resp.body();
    }

    private List<TickBar> parseKLines(JsonObject root) {
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        JsonArray timestamps = data.getArray("timestamp");
        JsonArray opens = data.getArray("open");
        JsonArray highs = data.getArray("high");
        JsonArray lows = data.getArray("low");
        JsonArray closes = data.getArray("close");
        JsonArray volumes = data.getArray("volume");
        JsonArray amounts = data.getArray("amount");   // TickFlow 自带成交额（元）
        if (timestamps == null || timestamps.size() == 0) return List.of();

        var bars = new ArrayList<TickBar>(timestamps.size());
        for (int i = 0; i < timestamps.size(); i++) {
            Long ts = timestamps.getLong(i);
            if (ts == null) continue;
            bars.add(new TickBar(
                Instant.ofEpochMilli(ts).atZone(CN_ZONE).toLocalDate(),
                bd(opens, i), bd(highs, i), bd(lows, i), bd(closes, i),
                lng(volumes, i), bd(amounts, i)));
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
        if (v instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        return BigDecimal.ZERO;
    }

    private static long lng(JsonArray arr, int i) {
        if (arr == null || i >= arr.size()) return 0L;
        Object v = arr.get(i);
        if (v instanceof Number n) return n.longValue();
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

        // 不能拿 close×volume 伪造成交额（量纲是手，差 100 倍，会被 BarNormalizer 判失败）
        @Override public BigDecimal amount() {
            return amount != null && amount.compareTo(BigDecimal.ZERO) > 0
                ? amount : BigDecimal.ZERO;
        }
    }
}
