package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Fetches key financial indicators from East Money datacenter.
 * CN: RPT_LICO_FN_CPD via SECURITY_CODE.
 * US/HK: RPT_USF10/HKF10_FN_GMAININDICATOR via SECUCODE.
 */
public final class FundamentalsClient {

    private static final String DATACENTER_URL = "https://datacenter-web.eastmoney.com/api/data/v1/get";

    private final HttpClient http;

    public FundamentalsClient() {
        this.http = DataUtils.HTTP;
    }

    public record FinIndicator(
        String reportDate, String reportType,
        Double revenue, Double revenueYoy,
        Double netProfit, Double netProfitYoy,
        Double grossMargin, Double netMargin,
        Double roe, Double roa,
        Double eps, Double bps,
        Double debtRatio, Double currentRatio
    ) {}

    public List<FinIndicator> fetch(String code, Market market) throws IOException, InterruptedException {
        String apiCode, reportName, filterField;

        if (market == Market.CN) {
            apiCode = code;
            reportName = "RPT_LICO_FN_CPD";
            filterField = "SECURITY_CODE";
        } else {
            apiCode = toSecuCode(code, market);
            String prefix = market == Market.HK ? "HK" : "US";
            reportName = "RPT_" + prefix + "F10_FN_GMAININDICATOR";
            filterField = "SECUCODE";
        }

        String url = DATACENTER_URL + "?reportName=" + reportName
            + "&columns=ALL"
            + "&filter=(" + filterField + "=%22" + URLEncoder.encode(apiCode, StandardCharsets.UTF_8) + "%22)"
            + "&pageNumber=1&pageSize=4"
            + (market == Market.CN ? "&source=HSF10&client=PC" : "&sortColumns=REPORT_DATE&sortTypes=-1&source=WEB&client=WEB");

        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/").GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) return List.of();
        return market == Market.CN
            ? parseLicp(JsonUtils.parseObject(resp.body()))
            : parseGmain(JsonUtils.parseObject(resp.body()));
    }

    /** Parse RPT_LICO_FN_CPD (CN stocks — new API). */
    private List<FinIndicator> parseLicp(JsonObject root) {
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
                r.getString("REPORTDATE"), "年报/季报",
                dbl(r, "TOTAL_OPERATE_INCOME"), dbl(r, "YSTZ"),
                dbl(r, "PARENT_NETPROFIT"), dbl(r, "SJLTZ"),
                dbl(r, "XSMLL"), null,
                dbl(r, "WEIGHTAVG_ROE"), null,
                dbl(r, "BASIC_EPS"), dbl(r, "BPS"),
                dbl(r, "YSHZ"), dbl(r, "SJLHZ")
            ));
        }
        return items;
    }

    /** Parse RPT_*F10_FN_GMAININDICATOR (US/HK stocks — old API). */
    private List<FinIndicator> parseGmain(JsonObject root) {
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

    public static String format(List<FinIndicator> indicators) {
        if (indicators.isEmpty()) return "暂无财务指标数据。";
        StringBuilder sb = new StringBuilder("关键财务指标 (最近4期):\n");
        sb.append("报告期 | 营收(亿) | 营收YoY% | 净利(亿) | 净利YoY% | 毛利率% | ROE% | EPS | 资产负债率% | 流动比率\n");
        for (var ind : indicators) {
            Double rev = ind.revenue() != null ? ind.revenue() / 1e8 : null;
            Double np = ind.netProfit() != null ? ind.netProfit() / 1e8 : null;
            sb.append(ind.reportDate()).append(" | ")
              .append(fmt(rev)).append(" | ").append(fmtPct(ind.revenueYoy())).append(" | ")
              .append(fmt(np)).append(" | ").append(fmtPct(ind.netProfitYoy())).append(" | ")
              .append(fmtPct(ind.grossMargin())).append(" | ")
              .append(fmtPct(ind.roe())).append(" | ")
              .append(fmt(ind.eps())).append(" | ").append(fmtPct(ind.debtRatio())).append(" | ")
              .append(fmt(ind.currentRatio())).append("\n");
        }
        return sb.toString();
    }

    private static String toSecuCode(String code, Market market) {
        return switch (market) {
            case US -> code + (code.length() <= 4 ? ".O" : ".N");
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
