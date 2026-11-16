package com.jujin.harness.market.client;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.http.AgentHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * 新浪 money 日线客户端 — 第二锚点降级源（腾讯熔断时的 raw 增量补齐）。
 *
 * <p>接口：{@code CN_MarketData.getKLineData?symbol={sh|sz|bj}{code}&scale=240}
 * 返回原始价（未复权）→ NONE 口径，volume 按股（写入前换算为手，与库内一致）。
 * 北交所 bj 前缀实测有效（92 开头）。
 *
 * <p>限速 1500ms 全局串行——新浪对 burst（≥3 并发）有 ~10 分钟惩罚窗口，
 * 慢速是可持续前提（AGENTS.md Operations）。走统一 HTTP 门面。
 */
public final class SinaKLineClient {

    private static final Logger LOG = LoggerFactory.getLogger(SinaKLineClient.class);
    private static final String URL =
        "https://money.finance.sina.com.cn/quotes_service/api/json_v2.php/CN_MarketData.getKLineData";

    /** 备用源限流 — 相邻请求最小间隔（全局，跨线程/实例）。新浪惩罚敏感，取 1.5s。
     *  包内共享：quote 与 kline 同属新浪 money 生态，共用一把闸防叠加触发惩罚窗口。 */
    static final IntervalRateLimiter RATE_LIMITER =
        new IntervalRateLimiter("SinaRateLimiter", 1500, 0) {};

    private final AgentHttpClient http;

    public SinaKLineClient() {
        this(AgentHttpClient.defaultInstance());
    }

    public SinaKLineClient(AgentHttpClient http) {
        this.http = http;
    }

    /** volume 已换算为手（与库内一致）；amount 新浪无 → 0（与脚本/App 新浪路径一致）。 */
    public record SinaBar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                          BigDecimal close, long volume) implements KLineBar {
        @Override public BigDecimal amount() { return BigDecimal.ZERO; }
        @Override public String adjust() { return "NONE"; }
    }

    private static String prefix(String code) {
        return com.jujin.harness.market.TickerNormalizer.marketPrefix(code);
    }

    /**
     * 拉取 [from, to] 的日线（raw，volume 已换算为手）。
     * 无数据/区间外返回空列表；网络失败抛 IOException（调用方决定降级）。
     */
    public List<KLineBar> fetchDay(String code, LocalDate from, LocalDate to)
            throws IOException, InterruptedException {
        RATE_LIMITER.acquire();
        long days = Math.max(10, ChronoUnit.DAYS.between(from, to) + 5);
        int datalen = (int) Math.min(days, 300);
        String url = URL + "?symbol=" + prefix(code) + code
            + "&scale=240&ma=no&datalen=" + datalen;
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", "Mozilla/5.0")
            .header("Referer", "https://finance.sina.com.cn/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200)
            throw new IOException("sina kline HTTP " + resp.statusCode());
        return parse(code, resp.body(), from, to);
    }

    private List<KLineBar> parse(String code, String body, LocalDate from, LocalDate to) {
        var out = new ArrayList<KLineBar>();
        JsonArray arr = JsonUtils.parseArray(body);
        if (arr == null) return out;   // 惩罚窗口返回空/非 JSON → 空列表
        for (int i = 0; i < arr.size(); i++) {
            var o = arr.getObject(i);
            String day = o.getString("day");
            if (day == null || day.length() < 10) continue;
            LocalDate d = LocalDate.parse(day.substring(0, 10));
            if (d.isBefore(from) || d.isAfter(to)) continue;
            try {
                long shares = Long.parseLong(o.getString("volume"));
                // 量纲按板块：主板/创业板 新浪按股 → /100 换算为手；科创板（688）
                // 新浪 volume 与腾讯库内同为股——直接使用（实测对齐，误 /100 会被
                // AnchorValidator 量纲校验 100 倍拒绝）
                long lots = code.startsWith("688") ? shares : Math.round(shares / 100.0);
                out.add(new SinaBar(d,
                    new BigDecimal(o.getString("open")),
                    new BigDecimal(o.getString("high")),
                    new BigDecimal(o.getString("low")),
                    new BigDecimal(o.getString("close")),
                    lots));
            } catch (Exception e) {
                LOG.debug("sina bar parse skip {} {}: {}", day, e.getMessage());
            }
        }
        return out;
    }
}
