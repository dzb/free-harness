package com.jujin.harness.market.client;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.HttpClientFacade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * 东财 push2 统一访问 — host 轮换 + EmRateLimiter + Referer 的单一实现。
 *
 * <p>2026-11-15 重复清理：此前 SignalDataClient / StockInfoEnricher / SectorCollector
 * 三处各写一份（host 数组也重复定义三次），语义差异在"非 200 如何处理"：
 * <ul>
 *   <li>{@link #get} — 原样返回状态码 + body（调用方自行判断，SignalDataClient 语义）</li>
 *   <li>{@link #getJson} — 非 200 继续换 host，全失败抛最后一个（StockInfoEnricher 语义）</li>
 * </ul>
 *
 * <p>限流：{@link EmRateLimiter}（1s，push2 子域间歇被 CDN 拦的既有对策）。
 * host 轮换：push2 不通时回退 push2delay（同接口延迟行情）。
 */
public final class EmHttp {

    private static final Logger LOG = LoggerFactory.getLogger(EmHttp.class);

    /** 东财 push2 接口可用 host 轮换表 — push2 网络不通时回退 push2delay（延迟行情）。 */
    public static final String[] HOSTS = {
        "https://push2.eastmoney.com",
        "https://push2delay.eastmoney.com",
    };

    /** 默认 Referer（行情类接口）。 */
    public static final String DEFAULT_REFERER = "https://quote.eastmoney.com/";

    static final Duration TIMEOUT = Duration.ofSeconds(8);

    private EmHttp() {}

    /** 原始响应（状态码 + body）。 */
    public record Response(int status, String body) {
        public boolean ok() { return status == 200; }
    }

    /** 按 host 轮换 GET，返回首个"无 IO 异常"的响应（含非 200——调用方自行处置）。
     *  全失败抛异常。与 {@link #getJson} 是两种刻意契约：这里透传状态码，那里非 200 换 host。 */
    public static Response get(HttpClientFacade http, String pathAndQuery, String referer)
            throws IOException, InterruptedException {
        IOException last = null;
        for (String host : HOSTS) {
            try {
                EmRateLimiter.INSTANCE.acquire();
                var req = HttpRequest.newBuilder().uri(URI.create(host + pathAndQuery))
                    .timeout(TIMEOUT)
                    .header("User-Agent", DataUtils.UA)
                    .header("Referer", referer != null ? referer : DEFAULT_REFERER)
                    .GET().build();
                var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                return new Response(resp.statusCode(), resp.body());
            } catch (IOException e) {
                last = e;
                LOG.debug("eastmoney host {} failed: {}", host, e.getMessage());
            }
        }
        throw last != null ? last : new IOException("no eastmoney host available");
    }

    /**
     * 按 host 轮换 GET，只接受 200（非 200 继续换 host——东财 CDN 拦截靠此自愈）；
     * 全部失败抛最后一个异常。返回解析后的 JSON 对象。
     * 与 {@link #get} 是两种刻意契约，勿合并（轮次 2 审计判定）。
     */
    public static com.jujin.freeway.commons.json.JsonObject getJson(
            HttpClientFacade http, String pathAndQuery, String referer)
            throws IOException, InterruptedException {
        IOException last = null;
        for (String host : HOSTS) {
            try {
                EmRateLimiter.INSTANCE.acquire();
                var req = HttpRequest.newBuilder().uri(URI.create(host + pathAndQuery))
                    .timeout(TIMEOUT)
                    .header("User-Agent", DataUtils.UA)
                    .header("Referer", referer != null ? referer : DEFAULT_REFERER)
                    .GET().build();
                var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    last = new IOException("HTTP " + resp.statusCode());
                    continue;
                }
                return com.jujin.freeway.commons.json.JsonUtils.parseObject(resp.body());
            } catch (IOException e) {
                last = e;
                LOG.debug("eastmoney host {} failed: {}", host, e.getMessage());
            }
        }
        throw last != null ? last : new IOException("no eastmoney host available");
    }
}
