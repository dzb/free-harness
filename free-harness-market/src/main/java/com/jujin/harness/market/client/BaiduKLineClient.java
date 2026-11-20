package com.jujin.harness.market.client;

import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.KLineBar;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fetches K-line with MA5/MA10/MA20 from Baidu Finance (股市通).
 * Column order: [timestamp, time, open, close, volume, high, low,
 * amount, range, ratio, turnoverratio, preClose,
 * ma5avgprice, ma5volume, ma10avgprice, ma10volume, ma20avgprice, ma20volume]
 */
public final class BaiduKLineClient {

    private static final String URL =
        "https://finance.pae.baidu.com/selfselect/getstockquotation";
    private static final Logger LOG = LoggerFactory.getLogger(BaiduKLineClient.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private final com.jujin.harness.market.http.HttpClientFacade http;

    public BaiduKLineClient() {
        this(com.jujin.harness.market.http.HttpClientFacade.defaultInstance());
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public BaiduKLineClient(com.jujin.harness.market.http.HttpClientFacade http) {
        this.http = http;
    }

    public record BaiduKLine(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                             BigDecimal close, long volume, BigDecimal amount,
                             BigDecimal ma5, BigDecimal ma10, BigDecimal ma20) implements KLineBar {}

    /** 备用源限流 — 相邻请求最小间隔（全局，跨线程/实例）。 */
    private static final IntervalRateLimiter RATE_LIMITER =
        new IntervalRateLimiter("BaiduRateLimiter", 500, 0) {};

    public List<BaiduKLine> fetch(String code) throws IOException, InterruptedException {
        RATE_LIMITER.acquire();
        String qs = "all=1&isStock=true&newFormat=1"
            + "&group=quotation_kline_ab&finClientType=pc&ktype=1"
            + "&code=" + java.net.URLEncoder.encode(code, java.nio.charset.StandardCharsets.UTF_8);
        var req = HttpRequest.newBuilder()
            .uri(URI.create(URL + "?" + qs))
            .timeout(Duration.ofSeconds(5))
            .header("Accept", "application/vnd.finance-web.v1+json")
            .header("Referer", "https://gushitong.baidu.com/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException("baidu kline HTTP " + resp.statusCode());
        }
        return parse(resp.body());
    }

    public List<BaiduKLine> fetchRecent(String code, int count) throws IOException, InterruptedException {
        List<BaiduKLine> all = fetch(code);
        int from = Math.max(0, all.size() - count);
        return List.copyOf(all.subList(from, all.size()));
    }

    /** 源口径声明：volume/amount 列含义未核实 → UNKNOWN（拒绝入市）。 */
    public static com.jujin.harness.market.normalize.SourceSpec spec() {
        return com.jujin.harness.market.normalize.Sources.BAIDU;
    }

    /** 解析（包可见：golden sample 测试）。 */
    List<BaiduKLine> parse(String body) {
        JsonObject root = JsonUtils.parseObject(body);
        JsonObject result = root.getObject("Result");
        if (result == null) return List.of();
        JsonObject md = result.getObject("newMarketData");
        if (md == null) return List.of();

        String raw = md.getString("marketData");
        if (raw == null || raw.isBlank()) return List.of();

        List<BaiduKLine> lines = new ArrayList<>();
        for (String row : raw.split(";")) {
            if (row.isBlank()) continue;
            String[] cols = row.split(",");
            if (cols.length < 8) continue;
            try {
                long epoch = Long.parseLong(cols[0]);
                // 坏值（"--"/"N/A"/解析失败）→ 返回 null → 整行跳过，避免 0 价脏 bar 落库
                BigDecimal open = bdOrNull(cols, 2);
                BigDecimal low = bdOrNull(cols, 5);
                BigDecimal high = bdOrNull(cols, 6);
                BigDecimal close = bdOrNull(cols, 3);
                if (open == null || low == null || high == null || close == null) {
                    LOG.warn("Skipping Baidu K-line row with bad prices: {}", row);
                    continue;
                }
                lines.add(new BaiduKLine(
                    Instant.ofEpochSecond(epoch).atZone(SHANGHAI).toLocalDate(),
                    open, high, low, close,
                    Long.parseLong(cols[4]), bdOrNull(cols, 7),
                    bdOrNull(cols, 12), bdOrNull(cols, 14), bdOrNull(cols, 16)
                ));
            } catch (Exception e) {
                LOG.warn("Failed to parse Baidu K-line row: {}", e.getMessage());
            }
        }
        return List.copyOf(lines);
    }

    private static BigDecimal bd(String s) { return parseDecimal(s); }
    private static BigDecimal bdOrNull(String[] cols, int i) {
        if (i >= cols.length) return null;
        return parseDecimal(cols[i]);
    }
    private static BigDecimal parseDecimal(String s) {
        if (s == null || s.isBlank() || s.equals("--") || s.equals("N/A")) return null;
        try { return new BigDecimal(s); }
        catch (NumberFormatException e) { return null; }
    }
}
