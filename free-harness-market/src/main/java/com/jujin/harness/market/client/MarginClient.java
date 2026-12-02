package com.jujin.harness.market.client;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.HttpClientFacade;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 两融数据（东方财富数据中心）— 市场级历史汇总 + 个股融资融券明细。
 *
 * <p>市场级用 {@code RPTA_RZRQ_LSHJ}：一次请求给最近 250 个交易日的融资余额
 * （{@code RZYE}）、融资买入/偿还/净买入（{@code RZMRE/RZCHE/RZJME}）、融券余额
 * （{@code RQYE}）、两融余额（{@code RZRQYE}）与融资余额占流通市值比（{@code RZYEZB}）。
 * 它比逐只股票求和稳定：单位统一为元，且不会漏掉当日新纳入标的。
 *
 * <p>个股用 {@code RPTA_WEB_RZRQ_GGMX}：按 {@code SCODE} 过滤，返回同一组字段。
 * 两个报表都是交易所披露后的 T+1 数据（通常收盘后晚间更新）。
 *
 * <p>接口未公开契约：字段显式映射；月份/日期做字符串截断；失败向上抛由工具层降级。
 */
public final class MarginClient {

    private static final String HOST = "https://datacenter.eastmoney.com";
    private static final String PATH = "/api/data/v1/get";
    private static final IntervalRateLimiter LIMITER =
        new IntervalRateLimiter("MarginRateLimiter", 800, 200) {};

    /** 市场级两融（余额单位：元；pct 为百分数）。 */
    public record MarketPoint(LocalDate date, double financingBalance, double financingBuy,
                              double financingRepay, double financingNet,
                              double lendingBalance, double totalBalance,
                              Double financingBalancePct, double floatMarketCap,
                              String source) {}

    /** 个股两融（余额单位：元）。 */
    public record StockPoint(LocalDate date, double financingBalance, double financingBuy,
                             double financingRepay, double financingNet,
                             double lendingBalance, double totalBalance, String source) {}

    private final HttpClientFacade http;

    @com.jujin.freeway.ioc.annotation.Inject
    public MarginClient(HttpClientFacade http) { this.http = http; }

    /** 最近 N 个交易日的市场两融合计（新→旧）。 */
    public List<MarketPoint> marketHistory(int limit) throws IOException, InterruptedException {
        int size = Math.max(1, Math.min(250, limit));
        JsonArray data = query("RPTA_RZRQ_LSHJ", null, size, "DIM_DATE");
        var out = new ArrayList<MarketPoint>();
        if (data == null) return out;
        for (int i = 0; i < data.size(); i++) {
            JsonObject o = data.getObject(i);
            if (o == null) continue;
            LocalDate date = date(str(o, "DIM_DATE"));
            if (date == null) continue;
            out.add(new MarketPoint(date,
                dbl(o, "RZYE"), dbl(o, "RZMRE"), dbl(o, "RZCHE"), dbl(o, "RZJME"),
                dbl(o, "RQYE"), dbl(o, "RZRQYE"), dblObj(o, "RZYEZB"),
                dbl(o, "LTSZ"), "eastmoney-margin"));
        }
        return out;
    }

    /** 个股最近 N 个交易日融资融券明细（新→旧）。 */
    public List<StockPoint> stockHistory(String code, int limit)
            throws IOException, InterruptedException {
        if (code == null || !code.matches("\\d{6}")) {
            throw new IllegalArgumentException("需要 6 位股票代码: " + code);
        }
        int size = Math.max(1, Math.min(120, limit));
        String filter = "(SCODE=\"" + code + "\")";
        JsonArray data = query("RPTA_WEB_RZRQ_GGMX", filter, size, "DATE");
        var out = new ArrayList<StockPoint>();
        if (data == null) return out;
        for (int i = 0; i < data.size(); i++) {
            JsonObject o = data.getObject(i);
            if (o == null) continue;
            LocalDate date = date(str(o, "DATE"));
            if (date == null) continue;
            out.add(new StockPoint(date,
                dbl(o, "RZYE"), dbl(o, "RZMRE"), dbl(o, "RZCHE"), dbl(o, "RZJME"),
                dbl(o, "RQYE"), dbl(o, "RZRQYE"), "eastmoney-margin"));
        }
        return out;
    }

    private JsonArray query(String report, String filter, int size, String sortColumn)
            throws IOException, InterruptedException {
        var q = new StringBuilder()
            .append("reportName=").append(URLEncoder.encode(report, StandardCharsets.UTF_8))
            .append("&columns=ALL&pageNumber=1&pageSize=").append(size)
            .append("&sortColumns=").append(URLEncoder.encode(sortColumn, StandardCharsets.UTF_8))
            .append("&sortTypes=-1&source=WEB&client=WEB");
        if (filter != null) {
            q.append("&filter=").append(URLEncoder.encode(filter, StandardCharsets.UTF_8));
        }
        LIMITER.acquire();
        var req = HttpRequest.newBuilder(URI.create(HOST + PATH + "?" + q))
            .timeout(Duration.ofSeconds(20))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/rzrq/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("eastmoney margin HTTP " + resp.statusCode());
        }
        JsonObject root = JsonUtils.parseObject(resp.body());
        JsonObject result = root != null ? root.getObject("result") : null;
        return result != null ? result.getArray("data") : null;
    }

    private static String str(JsonObject o, String k) {
        Object v = o.get(k);
        return v != null ? String.valueOf(v) : null;
    }

    private static LocalDate date(String s) {
        if (s == null || s.length() < 10) return null;
        try { return LocalDate.parse(s.substring(0, 10)); } catch (Exception e) { return null; }
    }

    private static double dbl(JsonObject o, String k) {
        try { return o.getDouble(k); } catch (Exception e) { return 0; }
    }

    private static Double dblObj(JsonObject o, String k) {
        try { return o.getDouble(k); } catch (Exception e) { return null; }
    }
}
