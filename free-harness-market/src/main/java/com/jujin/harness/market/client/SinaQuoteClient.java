package com.jujin.harness.market.client;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.GlobalQuote;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.http.AgentHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;

/**
 * 新浪实时行情客户端 — 腾讯 quote 熔断/空返时的第二源。
 *
 * <p>接口：{@code hq.sinajs.cn/list={sh|sz|bj}{code}}，GBK 编码，无需 key。
 * 2022 年后加防盗链——必须带 {@code Referer: https://finance.sina.com.cn}。
 *
 * <p>字段序（逗号分隔，A 股 33 段）：0名称 1开 2昨收 3现价 4最高 5最低
 * 6买一价 7卖一价 8成交量(股) 9成交额(元) … 30日期 31时间。
 * 停牌股现价为 0——回落昨收并标注，诊断场景停牌常见，"拿不到"比"错价"更误导。
 *
 * <p>限流与 {@link SinaKLineClient} 共用一把闸（新浪惩罚敏感）。
 * PE/PB/股息率新浪 quote 不提供——由 QuoteService 本地补齐（fin_data TTM/BPS）。
 */
public final class SinaQuoteClient {

    private static final Logger LOG = LoggerFactory.getLogger(SinaQuoteClient.class);
    private static final String URL = "https://hq.sinajs.cn/list=";
    private static final Charset GBK = Charset.forName("GBK");

    public SinaQuoteClient() {
        this(AgentHttpClient.defaultInstance());
    }

    public SinaQuoteClient(AgentHttpClient http) {
        this.http = http;
    }

    private final AgentHttpClient http;

    /** 单只实时报价；无数据/解析失败返回 null（调用方决定是否再降级）。 */
    public GlobalQuote fetchOne(String code) throws IOException, InterruptedException {
        SinaKLineClient.RATE_LIMITER.acquire();
        String url = URL + com.jujin.harness.market.TickerNormalizer.marketPrefix(code) + code;
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", com.jujin.harness.market.DataUtils.UA)
            .header("Referer", "https://finance.sina.com.cn/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        if (resp.statusCode() != 200) {
            LOG.debug("sina quote HTTP {} for {}", resp.statusCode(), code);
            return null;
        }
        return parse(code, resp.body());
    }

    private GlobalQuote parse(String code, String body) {
        // var hq_str_sz000538="云南白药,102.10,101.50,101.80,...,2026-11-16,15:00:00,00";
        int eq = body.indexOf('=');
        int q0 = body.indexOf('"');
        int q1 = body.lastIndexOf('"');
        if (eq < 0 || q0 < 0 || q1 <= q0) return null;
        String[] f = body.substring(q0 + 1, q1).split(",");
        if (f.length < 32) return null;
        try {
            String name = f[0].strip();
            BigDecimal open = num(f[1]), lastClose = num(f[2]), price = num(f[3]);
            BigDecimal high = num(f[4]), low = num(f[5]);
            long shares = f[8].isBlank() ? 0 : Long.parseLong(f[8].split("\\.")[0]);
            BigDecimal amount = num(f[9]);
            boolean suspended = price.signum() == 0;
            BigDecimal cur = suspended ? lastClose : price;
            if (cur == null || cur.signum() == 0) return null;
            BigDecimal changePct = null;
            if (lastClose != null && lastClose.signum() > 0) {
                changePct = cur.subtract(lastClose)
                    .multiply(BigDecimal.valueOf(100))
                    .divide(lastClose, 2, java.math.RoundingMode.HALF_UP);
            }
            var q = GlobalQuote.builder(StockIdentity.of(code, Market.CN))
                .name(name).curPrice(cur).lastClose(lastClose)
                .open(open).high(high).low(low)
                .volume(suspended ? 0 : DataUtils.lotsFromShares(code, shares)) // 股→手单源
                .amount(amount)
                .changePct(changePct)
                .timestamp(java.time.Instant.now())
                .source(suspended ? "sina(停牌,昨收)" : "sina")
                .build();
            return q;
        } catch (Exception e) {
            LOG.debug("sina quote parse fail {}: {}", code, e.getMessage());
            return null;
        }
    }

    private static BigDecimal num(String s) {
        if (s == null || s.isBlank()) return null;
        try { return new BigDecimal(s.strip()); }
        catch (NumberFormatException e) { return null; }
    }

    /** 批量接口存在但单只回退场景足够——批量仍走腾讯，失败由调用方逐只降级。 */
    public java.util.Map<String, GlobalQuote> fetch(java.util.List<String> codes)
            throws IOException, InterruptedException {
        var out = new java.util.LinkedHashMap<String, GlobalQuote>();
        for (String c : codes) {
            GlobalQuote q = fetchOne(c);
            if (q != null) out.put(c, q);
        }
        return out;
    }
}
