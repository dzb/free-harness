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
import java.util.Comparator;
import java.util.List;

/**
 * 北向资金（沪股通 + 深股通）每日**成交额**与十大活跃股。
 *
 * <p><b>口径边界</b>：沪深港交易所自 2024-08-19 起不再披露北向每日净买入/净卖出，
 * 只保留每日成交总额、成交笔数、前十大活跃证券的成交额（且没有买卖方向）。
 * 因此本客户端<b>不提供、也不伪造净流入</b>；{@link Snapshot#netAvailable()} 恒为 false。
 * 需要判断方向时只能看季度持股变化或龙虎榜沪/深股通专用席位。
 *
 * <p>报表：
 * <ul>
 *   <li>{@code RPT_MUTUAL_DEAL_HISTORY}：MUTUAL_TYPE 001=沪股通、003=深股通、005=北向合计；
 *       {@code DEAL_AMT} 单位为百万元（除以 100 得亿元），{@code DEAL_NUM} 为成交笔数</li>
 *   <li>{@code RPT_MUTUAL_TOP10DEAL}：当日十大活跃股，{@code DEAL_AMT} 单位为元；
 *       {@code NET_BUY_AMT} 在北向侧为 null</li>
 * </ul>
 */
public final class NorthboundClient {

    private static final String HOST = "https://datacenter.eastmoney.com";
    private static final String PATH = "/api/data/v1/get";
    private static final IntervalRateLimiter LIMITER =
        new IntervalRateLimiter("NorthboundRateLimiter", 800, 200) {};

    public static final String NET_DISCLOSURE_NOTE =
        "沪深港交易所自 2024-08-19 起停止披露北向每日净买入/净卖出；"
            + "此处只有成交额（活跃度），不能据此判断资金方向。";

    /** 单日北向成交额（亿元）与笔数。 */
    public record Turnover(LocalDate date, double totalYi, double shYi, double szYi,
                           long totalDeals, String source) {}

    /** 十大活跃股（成交额，不含买卖方向）。 */
    public record ActiveStock(String code, String name, String channel,
                              double turnoverYi, Double mutualRatio, Double changePct) {}

    public record Snapshot(LocalDate date, Turnover turnover, List<ActiveStock> top,
                           boolean netAvailable, String note, String source) {}

    private final HttpClientFacade http;

    @com.jujin.freeway.ioc.annotation.Inject
    public NorthboundClient(HttpClientFacade http) { this.http = http; }

    /** 最近交易日的北向成交额 + 前 topN 活跃股。 */
    public Snapshot latest(int topN) throws IOException, InterruptedException {
        int n = Math.max(1, Math.min(20, topN));
        // 多取两天，避免最新日期只有部分通道数据时误报
        JsonArray rows = query("RPT_MUTUAL_DEAL_HISTORY", null, 12, "TRADE_DATE");
        if (rows == null || rows.size() == 0) {
            throw new IOException("北向成交数据为空");
        }
        String latestDate = null;
        for (int i = 0; i < rows.size(); i++) {
            JsonObject o = rows.getObject(i);
            String d = o != null ? str(o, "TRADE_DATE") : null;
            if (d != null && d.length() >= 10 && (latestDate == null || d.substring(0, 10).compareTo(latestDate) > 0)) {
                latestDate = d.substring(0, 10);
            }
        }
        if (latestDate == null) throw new IOException("北向成交数据缺少交易日");

        double total = 0, sh = 0, sz = 0;
        long deals = 0;
        for (int i = 0; i < rows.size(); i++) {
            JsonObject o = rows.getObject(i);
            String rowDate = o != null ? str(o, "TRADE_DATE") : null;
            if (rowDate == null || rowDate.length() < 10
                || !latestDate.equals(rowDate.substring(0, 10))) continue;
            String type = str(o, "MUTUAL_TYPE");
            double amt = dbl(o, "DEAL_AMT") / 100.0;   // 百万元 → 亿元
            if ("001".equals(type)) sh = amt;
            else if ("003".equals(type)) sz = amt;
            else if ("005".equals(type)) {
                total = amt;
                deals = (long) dbl(o, "DEAL_NUM");
            }
        }
        if (total <= 0) total = sh + sz;
        LocalDate date = LocalDate.parse(latestDate);
        var turnover = new Turnover(date, round2(total), round2(sh), round2(sz),
            deals, "eastmoney-northbound");

        String filter = "(TRADE_DATE='" + latestDate + "')";
        JsonArray topRows = query("RPT_MUTUAL_TOP10DEAL", filter, 80, "TRADE_DATE");
        var top = new ArrayList<ActiveStock>();
        if (topRows != null) {
            for (int i = 0; i < topRows.size(); i++) {
                JsonObject o = topRows.getObject(i);
                if (o == null) continue;
                String type = str(o, "MUTUAL_TYPE");
                String channel = "001".equals(type) ? "沪股通" : "003".equals(type) ? "深股通" : null;
                if (channel == null) continue;
                String code = str(o, "SECURITY_CODE");
                String name = str(o, "SECURITY_NAME");
                if (code == null || name == null) continue;
                top.add(new ActiveStock(code, name, channel,
                    round2(dbl(o, "DEAL_AMT") / 1e8),
                    dblObj(o, "MUTUAL_RATIO"), dblObj(o, "CHANGE_RATE")));
            }
        }
        top.sort(Comparator.comparingDouble(ActiveStock::turnoverYi).reversed());
        if (top.size() > n) top = new ArrayList<>(top.subList(0, n));
        return new Snapshot(date, turnover, List.copyOf(top), false,
            NET_DISCLOSURE_NOTE, "eastmoney-northbound");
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
            .header("Referer", "https://data.eastmoney.com/hsgt/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("eastmoney northbound HTTP " + resp.statusCode());
        }
        JsonObject root = JsonUtils.parseObject(resp.body());
        JsonObject result = root != null ? root.getObject("result") : null;
        return result != null ? result.getArray("data") : null;
    }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }

    private static String str(JsonObject o, String k) {
        Object v = o.get(k);
        return v != null ? String.valueOf(v) : null;
    }

    private static double dbl(JsonObject o, String k) {
        try { return o.getDouble(k); } catch (Exception e) { return 0; }
    }

    private static Double dblObj(JsonObject o, String k) {
        try { return o.getDouble(k); } catch (Exception e) { return null; }
    }
}
