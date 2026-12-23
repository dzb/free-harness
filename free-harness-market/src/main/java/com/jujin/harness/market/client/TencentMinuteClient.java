package com.jujin.harness.market.client;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.minute.MinuteBar;
import com.jujin.harness.market.minute.MinutePeriod;
import com.jujin.harness.market.minute.MinuteSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 腾讯分钟线客户端 — {@code /appstock/app/kline/mkline}。
 *
 * <p>与日线客户端共用三入口轮换、{@link TencentRateLimiter} 与入口冷却台账
 * （分钟线与日线打的是同一组网关，风控不分开算）。单次最多 {@value #MAX_COUNT} 根：
 * m1≈2.7 个交易日、m5≈13 日、m15≈40 日、m30≈80 日、m60≈160 日。
 *
 * <p>字段顺序：{@code time, open, close, high, low, volume, {}, turnover}。
 * 成交量为手；第 8 字段 ≈ 换手率×100（用当日成交量/流通股本复核过）。
 *
 * <p>分钟线为**不复权**口径，只用于事后校验与诊断佐证，不参与回测/评分。
 */
public final class TencentMinuteClient implements MinuteSource {

    private static final Logger LOG = LoggerFactory.getLogger(TencentMinuteClient.class);
    private static final String MKLINE_PATH = "/appstock/app/kline/mkline";

    /**
     * 分钟线专用入口顺序。2026-12-23 实测：web.ifzq.gtimg.cn 的 mkline 返回
     * 301 → web3.ifzq.gtimg.cn（该域名 NXDOMAIN）；另两个镜像仍直接 200。
     * 先走可用镜像，保留 web 作为末位兜底（等上游修好重定向后无需再改）。
     * 冷却台账仍与日线共用（同一组网关，风控不分开算）。
     */
    static final List<String> HOSTS = List.of(
        "https://ifzq.gtimg.cn",
        "https://proxy.finance.qq.com/ifzqgtimg",
        "https://web.ifzq.gtimg.cn");

    /** 腾讯服务端单次上限（实测 640；传更大值仍被截到 640）。 */
    public static final int MAX_COUNT = 640;

    /** 原始 HTTP 取文本口（测试注入）。 */
    @FunctionalInterface
    public interface RawFetcher {
        String fetch(String url) throws Exception;
    }

    private final HttpClientFacade http;
    private volatile RawFetcher rawFetcher = this::httpGetBody;

    public TencentMinuteClient() {
        this(HttpClientFacade.defaultInstance());
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public TencentMinuteClient(HttpClientFacade http) {
        this.http = http;
    }

    /** 测试接缝：替换 HTTP 调用（不触网）。 */
    void setRawFetcherForTests(RawFetcher f) {
        this.rawFetcher = f != null ? f : this::httpGetBody;
    }

    @Override
    public List<MinuteBar> fetch(String code, MinutePeriod period, int count) throws IOException {
        if (period == null) period = MinutePeriod.defaultPeriod();
        String c = TickerNormalizer.normalize(code);
        if (c.isEmpty()) return List.of();
        if ("bj".equals(TickerNormalizer.marketPrefix(c))) {
            // 腾讯分钟线不支持北交所（与日线一致），明确返回空而不是反复试错
            LOG.debug("TencentMinute: 北交所无分钟线 {}", c);
            return List.of();
        }
        if (com.jujin.harness.market.collect.CollectSettings.tencentDisabled()) return List.of();

        int n = Math.max(1, Math.min(count <= 0 ? MAX_COUNT : count, MAX_COUNT));
        String sym = TickerNormalizer.qualified(c);
        String param = sym + "," + period.key() + ",," + n;
        String op = "minute_" + period.key();
        long start = System.nanoTime();
        try {
            List<MinuteBar> bars = fetchHosts(sym, param, period);
            com.jujin.harness.market.health.SourceHealth.record("tencent", op, true,
                (System.nanoTime() - start) / 1_000_000L, null);
            return bars;
        } catch (Exception e) {
            long cd = com.jujin.harness.market.health.SourceHealth.cooldownMsOf("tencent");
            String note = (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
                + (cd > 0 ? "（冷却剩余 " + cd / 1000 + "s）" : "");
            com.jujin.harness.market.health.SourceHealth.record("tencent", op, false,
                (System.nanoTime() - start) / 1_000_000L, note);
            if (e instanceof IOException io) throw io;
            throw new IOException("腾讯分钟线请求失败: " + e.getMessage(), e);
        }
    }

    private List<MinuteBar> fetchHosts(String sym, String param, MinutePeriod period)
            throws IOException, InterruptedException {
        if (TencentKLineClient.unavailableNow()) {
            throw new IOException("腾讯三个入口均不可用（冷却/熔断中）");
        }
        var errors = new ArrayList<String>();
        for (String host : HOSTS) {
            Long downUntil = TencentKLineClient.hostDownUntil(host);
            long now = TencentKLineClient.clockNowMs();
            if (downUntil != null && now < downUntil) {
                errors.add(host + ": 冷却中（剩余 " + (downUntil - now) / 1000 + "s）");
                continue;
            }
            if (TencentRateLimiter.INSTANCE.isBlocked()) {
                throw new IOException("腾讯限流中（全局熔断）");
            }
            TencentRateLimiter.INSTANCE.acquire();
            try {
                String body = rawFetcher.fetch(host + MKLINE_PATH + "?param=" + param);
                List<MinuteBar> bars = parse(body, sym, period);
                if (bars == null) {
                    TencentKLineClient.noteHostDown(host, "minute bad payload");
                    errors.add(host + ": 响应不是正常 JSON（风控页？）");
                    continue;
                }
                TencentKLineClient.clearHostDown(host);
                TencentRateLimiter.INSTANCE.noteSuccess();
                LOG.debug("tencent minute {} {} hit host={} bars={}", sym, period.key(), host, bars.size());
                return bars;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                TencentKLineClient.noteHostDown(host, e.getMessage());
                errors.add(host + ": " + (e.getMessage() != null
                    ? e.getMessage() : e.getClass().getSimpleName()));
            }
        }
        throw new IOException("腾讯分钟线三个入口均不可用: " + String.join("; ", errors));
    }

    /**
     * 解析 {@code mkline} 响应。
     *
     * @return 正常响应（含"无数据"）返回列表；坏 JSON/风控页返回 {@code null}
     */
    static List<MinuteBar> parse(String body, String sym, MinutePeriod period) {
        JsonObject root;
        try {
            root = JsonUtils.parseObject(body);
        } catch (Exception e) {
            return null;
        }
        if (root == null) return null;
        Integer code = root.getInt("code");
        if (code != null && code != 0) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        JsonObject stock = data.getObject(sym);
        if (stock == null) {
            // 响应键偶尔带大小写差异；有唯一子对象时兜底
            var keys = data.keySet();
            if (keys.size() == 1) stock = data.getObject(keys.iterator().next());
            if (stock == null) return List.of();
        }
        var arr = stock.getArray(period.key());
        if (arr == null) return List.of();
        var out = new ArrayList<MinuteBar>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            var row = arr.getArray(i);
            if (row == null || row.size() < 6) continue;
            try {
                String stamp = row.getString(0);
                if (stamp == null || stamp.length() < 12) continue;
                LocalDate date = LocalDate.of(
                    Integer.parseInt(stamp.substring(0, 4)),
                    Integer.parseInt(stamp.substring(4, 6)),
                    Integer.parseInt(stamp.substring(6, 8)));
                LocalTime time = LocalTime.of(
                    Integer.parseInt(stamp.substring(8, 10)),
                    Integer.parseInt(stamp.substring(10, 12)));
                BigDecimal open = bd(row.getString(1));
                BigDecimal close = bd(row.getString(2));
                BigDecimal high = bd(row.getString(3));
                BigDecimal low = bd(row.getString(4));
                long volume = (long) Double.parseDouble(row.getString(5));
                double turnover = row.size() > 7 ? dbl(row.getString(7)) / 100.0 : 0;
                if (open == null || close == null || high == null || low == null) continue;
                out.add(new MinuteBar(date, time, open, high, low, close, volume, turnover));
            } catch (Exception bad) {
                // 单行坏数据跳过，不拖垮整只股票
            }
        }
        return out;
    }

    private static BigDecimal bd(String s) {
        return s == null || s.isBlank() ? null : new BigDecimal(s.trim());
    }

    private static double dbl(String s) {
        try { return s == null || s.isBlank() ? 0 : Double.parseDouble(s.trim()); }
        catch (Exception e) { return 0; }
    }

    private String httpGetBody(String url) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://gu.qq.com/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("HTTP " + resp.statusCode());
        }
        return resp.body();
    }
}
