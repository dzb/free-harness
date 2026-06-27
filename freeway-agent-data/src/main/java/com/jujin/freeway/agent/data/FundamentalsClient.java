package com.jujin.freeway.agent.data;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * Fetches key financial indicators from East Money datacenter.
 * Covers CN, US, and HK stocks — zero auth required.
 */
public final class FundamentalsClient {

    private static final String DATACENTER_URL = "https://datacenter-web.eastmoney.com/api/data/v1/get";
    private static final String UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36";

    private final HttpClient http;

    public FundamentalsClient() {
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    /** Key financial indicator for a single reporting period. */
    public record FinIndicator(
        String reportDate, String reportType,
        Double revenue, Double revenueYoy,
        Double netProfit, Double netProfitYoy,
        Double grossMargin, Double netMargin,
        Double roe, Double roa,
        Double eps, Double bps,
        Double debtRatio, Double currentRatio
    ) {}

    /**
     * Fetch key financial indicators (GMAININDICATOR) for a stock.
     * @param code normalized stock code (e.g. "600519", "AAPL", "00700")
     * @param market target market
     */
    public List<FinIndicator> fetch(String code, Market market) throws IOException, InterruptedException {
        String secucode = toSecuCode(code, market);
        String marketPrefix = market == Market.HK ? "HK" : "US";
        String reportName = "RPT_" + marketPrefix + "F10_FN_GMAININDICATOR";

        String url = DATACENTER_URL + "?reportName=" + reportName
            + "&columns=ALL"
            + "&filter=(SECUCODE=%22" + URLEncoder.encode(secucode, StandardCharsets.UTF_8) + "%22)"
            + "&pageNumber=1&pageSize=4"
            + "&sortColumns=REPORT_DATE&sortTypes=-1"
            + "&source=WEB&client=WEB";

        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", UA)
            .header("Referer", "https://data.eastmoney.com/").GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) return List.of();
        return parseIndicators(JsonUtils.parseObject(resp.body()));
    }

    private List<FinIndicator> parseIndicators(JsonObject root) {
        if (root == null) return List.of();
        JsonObject result = root.getObject("result");
        if (result == null) return List.of();
        JsonArray data = result.getArray("data");
        if (data == null) return List.of();
        List<FinIndicator> items = new ArrayList<>();
        for (int i = 0; i < Math.min(data.size(), 4); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            items.add(new FinIndicator(
                r.getString("REPORT_DATE"), r.getString("REPORT_TYPE"),
                dbl(r, "OPERATE_INCOME"), dbl(r, "OPERATE_INCOME_YOY"),
                dbl(r, "PARENT_HOLDER_NETPROFIT"), dbl(r, "PARENT_HOLDER_NETPROFIT_YOY"),
                dbl(r, "GROSS_PROFIT_RATIO"), dbl(r, "NET_PROFIT_RATIO"),
                dbl(r, "ROE_AVG"), dbl(r, "ROA"),
                dbl(r, "BASIC_EPS"), dbl(r, "BPS"),
                dbl(r, "DEBT_ASSET_RATIO"), dbl(r, "CURRENT_RATIO")
            ));
        }
        return items;
    }

    /** Format indicators as text for LLM context. */
    public static String format(List<FinIndicator> indicators) {
        if (indicators.isEmpty()) return "暂无财务指标数据。";
        StringBuilder sb = new StringBuilder("关键财务指标 (最近4期):\n");
        sb.append("报告期 | 营收(亿) | 营收YoY% | 净利(亿) | 净利YoY% | 毛利率% | 净利率% | ROE% | ROA% | EPS | 资产负债率% | 流动比率\n");
        for (var ind : indicators) {
            sb.append(ind.reportDate()).append(" | ")
              .append(fmt(ind.revenue())).append(" | ").append(fmtPct(ind.revenueYoy())).append(" | ")
              .append(fmt(ind.netProfit())).append(" | ").append(fmtPct(ind.netProfitYoy())).append(" | ")
              .append(fmtPct(ind.grossMargin())).append(" | ").append(fmtPct(ind.netMargin())).append(" | ")
              .append(fmtPct(ind.roe())).append(" | ").append(fmtPct(ind.roa())).append(" | ")
              .append(fmt(ind.eps())).append(" | ").append(fmtPct(ind.debtRatio())).append(" | ")
              .append(fmt(ind.currentRatio())).append("\n");
        }
        return sb.toString();
    }

    private static String toSecuCode(String code, Market market) {
        return switch (market) {
            case US -> code + (code.length() <= 4 ? ".O" : ".N"); // crude: short=NASDAQ, long=NYSE
            case HK -> code + ".HK";
            case CN -> (code.startsWith("6") ? "SH" : "SZ") + code;
        };
    }

    private static Double dbl(JsonObject obj, String key) {
        Object v = obj.get(key);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return null; }
    }
    private static String fmt(Double v) { return v != null ? String.format("%.2f", v) : "-"; }
    private static String fmtPct(Double v) { return v != null ? String.format("%.1f%%", v) : "-"; }
}
