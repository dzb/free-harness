package com.jujin.harness.market.client;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.http.HttpClientFacade;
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
        this(HttpClientFacade.defaultInstance());
    }

    public SinaQuoteClient(HttpClientFacade http) {
        this.http = http;
    }

    private final HttpClientFacade http;

    /** 单只实时报价；无数据/解析失败返回 null（调用方决定是否再降级）。 */
    public StockQuote fetchOne(String code) throws IOException, InterruptedException {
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

    static StockQuote parse(String code, String body) {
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
            var q = StockQuote.builder(StockIdentity.of(code, Market.CN))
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

    /** 新浪 list= 一次最多实测可查数十只；分批上限（纯常量，边界可测）。 */
    static final int BATCH_SIZE = 50;

    /**
     * **真批量**报价：一次请求查多只（{@code list=sh600519,sz000333,...}），每批
     * {@value #BATCH_SIZE} 只；走新浪统一限流闸（1500ms）。
     *
     * <p>失败语义：**全部批次**都失败才抛 {@link IOException}；部分批次失败时返回已拿到的，
     * 缺失的由调用方逐码兜底。返回的 map 只含解析成功的代码（源端无数据/停牌无价的不在里面）。
     */
    public java.util.Map<String, StockQuote> fetchBatch(java.util.List<String> codes)
            throws IOException, InterruptedException {
        var out = new java.util.LinkedHashMap<String, StockQuote>();
        if (codes == null || codes.isEmpty()) return out;
        IOException firstError = null;
        for (var chunk : chunks(codes, BATCH_SIZE)) {
            SinaKLineClient.RATE_LIMITER.acquire();
            try {
                StringBuilder list = new StringBuilder();
                for (String c : chunk) {
                    if (list.length() > 0) list.append(',');
                    list.append(com.jujin.harness.market.TickerNormalizer.marketPrefix(c)).append(c);
                }
                String url = URL + list;
                var req = HttpRequest.newBuilder().uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", com.jujin.harness.market.DataUtils.UA)
                    .header("Referer", "https://finance.sina.com.cn")
                    .GET().build();
                var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
                if (resp.statusCode() != 200) {
                    throw new IOException("sina quote_batch HTTP " + resp.statusCode());
                }
                out.putAll(parseBatch(chunk, resp.body()));
            } catch (IOException e) {
                // 单批失败不丢弃已拿到的批次：>50 只时第二批失败仍返回第一批，
                // 缺失的由调用方逐码兜底（"能拿到几只返回几只"）。
                LOG.debug("sina quote_batch chunk failed ({} codes): {}", chunk.size(), e.getMessage());
                if (firstError == null) firstError = e;
            }
        }
        if (out.isEmpty() && firstError != null) throw firstError;   // 全部批次失败 = 真失败
        return out;
    }

    /** 分批（纯函数，边界 50/51 可测）。 */
    static java.util.List<java.util.List<String>> chunks(java.util.List<String> codes, int size) {
        var out = new java.util.ArrayList<java.util.List<String>>();
        int s = Math.max(1, size);
        for (int i = 0; i < codes.size(); i += s) {
            out.add(java.util.List.copyOf(codes.subList(i, Math.min(i + s, codes.size()))));
        }
        return out;
    }

    /** 解析多行响应（{@code var hq_str_sh600519="...";} 逐行），按请求代码取。 */
    static java.util.Map<String, StockQuote> parseBatch(java.util.List<String> codes, String body) {
        var out = new java.util.LinkedHashMap<String, StockQuote>();
        if (body == null || body.isBlank()) return out;
        var bySymbol = new java.util.HashMap<String, String>();
        var m = java.util.regex.Pattern
            .compile("hq_str_([a-z]{2}\\d{6})\\s*=\\s*\"([^\"]*)\"")
            .matcher(body);
        while (m.find()) bySymbol.put(m.group(1), m.group(2));
        for (String code : codes) {
            String sym = com.jujin.harness.market.TickerNormalizer.marketPrefix(code) + code;
            String csv = bySymbol.get(sym);
            if (csv == null || csv.isBlank()) continue;   // 源端无此 code（无效/退市）
            StockQuote q = parse(code,
                "hq_str_" + sym + "=\"" + csv + "\";");
            if (q != null) out.put(code, q);
        }
        return out;
    }

    /** 兼容旧调用：逐只（慢；批量请用 {@link #fetchBatch}）。 */
    public java.util.Map<String, StockQuote> fetch(java.util.List<String> codes)
            throws IOException, InterruptedException {
        var out = new java.util.LinkedHashMap<String, StockQuote>();
        for (String c : codes) {
            StockQuote q = fetchOne(c);
            if (q != null) out.put(c, q);
        }
        return out;
    }
}
