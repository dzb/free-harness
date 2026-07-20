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
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fetches key financial indicators from East Money datacenter.
 * CN: RPT_LICO_FN_CPD via SECURITY_CODE.
 * US/HK: RPT_USF10/HKF10_FN_GMAININDICATOR via SECUCODE.
 */
public final class FundamentalsClient {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsClient.class);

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
        Double debtRatio, Double currentRatio,
        Double opCashFlowPerShare,  // 每股经营现金流 MGJYXJJE
        Double totalAssets,         // 总资产 TOTAL_ASSETS
        Double totalEquity          // 归母权益 TOTAL_EQUITY
    ) {}

    /**
     * Compute trailing 12-month EPS for A-share stocks by decomposing cumulative
     * quarterly reports into single-quarter EPS and summing the most recent 4 quarters.
     * Returns null when data is insufficient.
     */
    public BigDecimal computeTtmEps(String code) {
        try {
            String url = DATACENTER_URL + "?reportName=RPT_LICO_FN_CPD"
                + "&columns=REPORTDATE,BASIC_EPS"
                + "&filter=(SECURITY_CODE=%22" + URLEncoder.encode(code, StandardCharsets.UTF_8) + "%22)"
                + "&pageNumber=1&pageSize=20&sortColumns=REPORTDATE&sortTypes=-1"
                + "&source=HSF10&client=PC";
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://data.eastmoney.com/").GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return null;

            JsonObject root = JsonUtils.parseObject(resp.body());
            if (root == null) return null;
            JsonObject result = root.getObject("result");
            if (result == null) return null;
            JsonArray data = result.getArray("data");
            if (data == null || data.size() < 5) return null;

            // Gather (date, cumulative EPS) pairs, oldest first
            var rows = new ArrayList<Map.Entry<String, Double>>();
            for (int i = 0; i < data.size(); i++) {
                JsonObject r = data.getObject(i);
                if (r == null) continue;
                String d = r.getString("REPORTDATE");
                Object epsObj = r.get("BASIC_EPS");
                if (d == null || epsObj == null) continue;
                try { rows.add(Map.entry(d, Double.parseDouble(epsObj.toString()))); }
                catch (NumberFormatException ignored) { }
            }
            rows.sort(Map.Entry.comparingByKey());

            // Decompose cumulative EPS → single-quarter EPS
            var quarters = new ArrayList<Double>();
            Double prevQ1 = null, prevH1Cum = null, prevQ3Cum = null;
            String prevYear = null;
            for (var row : rows) {
                String d = row.getKey();
                double cumEps = row.getValue();
                String y = d.substring(0, 4);
                String mmdd = d.substring(5, 10);

                // Reset per-year accumulators when year changes
                if (!y.equals(prevYear)) { prevQ1 = null; prevH1Cum = null; prevQ3Cum = null; prevYear = y; }

                double singleQ;
                switch (mmdd) {
                    case "03-31" -> { singleQ = cumEps; prevQ1 = cumEps; }          // Q1 only
                    case "06-30" -> { singleQ = cumEps - (prevQ1 != null ? prevQ1 : 0); prevH1Cum = cumEps; }  // H1 - Q1 = Q2
                    case "09-30" -> { singleQ = cumEps - (prevH1Cum != null ? prevH1Cum : 0); prevQ3Cum = cumEps; } // Q1-3 - H1 = Q3
                    case "12-31" -> { singleQ = cumEps - (prevQ3Cum != null ? prevQ3Cum : 0); } // FY - Q3cum = Q4
                    default -> { continue; }
                }
                // Guard against negative single-quarter EPS from data errors
                if (singleQ < 0) singleQ = 0;
                quarters.add(singleQ);
            }

            if (quarters.size() < 4) return null;
            // Sum last 4 single-quarter EPS
            double ttm = 0;
            for (int i = quarters.size() - 4; i < quarters.size(); i++) ttm += quarters.get(i);
            return BigDecimal.valueOf(Math.round(ttm * 100.0) / 100.0);
        } catch (Exception e) {
            return null; // graceful degradation — TTM PE is optional
        }
    }

    /** 获取基本面财务指标。 */
    public List<FinIndicator> fetch(StockIdentity stock) throws IOException, InterruptedException {
        String code = stock.code(); Market market = stock.market();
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
            + "&pageNumber=1&pageSize=20"
            + (market == Market.CN ? "&source=HSF10&client=PC" : "&sortColumns=REPORT_DATE&sortTypes=-1&source=WEB&client=WEB");

        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/").GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) return List.of();
        if (market != Market.CN)
            return parseGmain(JsonUtils.parseObject(resp.body()));

        // CN: 利润表 + 资产负债表合并
        var indicators = parseLicp(JsonUtils.parseObject(resp.body()));
        if (indicators.isEmpty()) return List.of();
        var bs = fetchBalanceSheet(apiCode);
        if (!bs.isEmpty()) indicators = mergeBalanceSheet(indicators, bs);
        return indicators;
    }

    /** 资产负债表条目: debtRatio, currentRatio, totalAssets, totalEquity。 */
    private record BsEntry(Double debtRatio, Double currentRatio, Double totalAssets, Double totalEquity) {}

    /** CN 资产负债表: RPT_DMSK_FN_BALANCE。 */
    private Map<String, BsEntry> fetchBalanceSheet(String code) {
        try {
            String url = DATACENTER_URL + "?reportName=RPT_DMSK_FN_BALANCE&columns=ALL"
                + "&filter=(SECURITY_CODE=%22" + URLEncoder.encode(code, StandardCharsets.UTF_8) + "%22)"
                + "&pageNumber=1&pageSize=20&source=HSF10&client=PC";
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://data.eastmoney.com/").GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return Map.of();
            return parseBalanceSheet(JsonUtils.parseObject(resp.body()));
        } catch (Exception e) {
            LOG.warn("Balance sheet fetch failed for {}: {}", code, e.getMessage());
            return Map.of();
        }
    }

    private Map<String, BsEntry> parseBalanceSheet(JsonObject root) {
        var map = new LinkedHashMap<String, BsEntry>();
        if (root == null) return map;
        JsonObject result = root.getObject("result");
        if (result == null) return map;
        JsonArray data = result.getArray("data");
        if (data == null) return map;
        for (int i = 0; i < data.size(); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            String date = r.getString("REPORT_DATE");
            if (date == null) continue;
            // 过滤API返回的异常负值(东财资产负债表常有数据质量问题)
            Double dr = dbl(r, "DEBT_ASSET_RATIO");
            Double cr = dbl(r, "CURRENT_RATIO");
            map.put(date, new BsEntry(
                dr != null && dr >= 0 ? dr : null,
                cr != null && cr >= 0 ? cr : null,
                dbl(r, "TOTAL_ASSETS"),
                dbl(r, "TOTAL_EQUITY")
            ));
        }
        return map;
    }

    /** 用资产负债表数据 fill BS 字段。按最接近的报告期匹配（±120天）。 */
    private static List<FinIndicator> mergeBalanceSheet(List<FinIndicator> indicators,
                                                         Map<String, BsEntry> bs) {
        // 预解析所有 BS 日期用于 closest-match
        var bsDates = bs.keySet().stream()
            .filter(k -> k.length() >= 10)
            .map(k -> LocalDate.parse(k.substring(0, 10)))
            .sorted()
            .toList();
        return indicators.stream().map(ind -> {
            String date = ind.reportDate();
            if (date == null || date.length() < 10) return ind;
            LocalDate indDate = LocalDate.parse(date.substring(0, 10));
            // 找最近的 BS 日期（优先精确匹配）
            String bestKey = null;
            long bestDiff = Long.MAX_VALUE;
            for (String k : bs.keySet()) {
                if (k.length() < 10) continue;
                LocalDate bsDate = LocalDate.parse(k.substring(0, 10));
                long diff = Math.abs(bsDate.toEpochDay() - indDate.toEpochDay());
                if (diff < bestDiff) { bestDiff = diff; bestKey = k; }
            }
            // 只接受 ±120 天内的匹配
            if (bestKey != null && bestDiff <= 120) {
                BsEntry b = bs.get(bestKey);
                return new FinIndicator(
                    ind.reportDate(), ind.reportType(),
                    ind.revenue(), ind.revenueYoy(),
                    ind.netProfit(), ind.netProfitYoy(),
                    ind.grossMargin(), ind.netMargin(),
                    ind.roe(), ind.roa(),
                    ind.eps(), ind.bps(),
                    b.debtRatio(), b.currentRatio(),
                    ind.opCashFlowPerShare(),
                    b.totalAssets(), b.totalEquity()
                );
            }
            return ind;
        }).toList();
    }

    /** Parse RPT_LICO_FN_CPD (CN stocks — new API). */
    private List<FinIndicator> parseLicp(JsonObject root) {
        if (root == null) return List.of();
        JsonObject result = root.getObject("result");
        if (result == null) return List.of();
        JsonArray data = result.getArray("data");
        if (data == null) return List.of();
        List<FinIndicator> items = new ArrayList<>();
        for (int i = 0; i < Math.min(data.size(), 20); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            Double rev = dbl(r, "TOTAL_OPERATE_INCOME");
            Double np = dbl(r, "PARENT_NETPROFIT");
            // RPT_LICO_FN_CPD 无 netMargin/debtRatio/currentRatio
            // netMargin 可从 netProfit/revenue 可靠推导（不含 noise 问题）
            Double netMargin = (rev != null && rev > 0 && np != null) ? np / rev * 100 : null;
            items.add(new FinIndicator(
                r.getString("REPORTDATE"), "年报/季报",
                rev, dbl(r, "YSTZ"),
                np, dbl(r, "SJLTZ"),
                dbl(r, "XSMLL"), netMargin,
                dbl(r, "WEIGHTAVG_ROE"), null,
                dbl(r, "BASIC_EPS"), dbl(r, "BPS"),
                null, null,
                dbl(r, "MGJYXJJE"), // 每股经营现金流
                null, null          // totalAssets/totalEquity 由 BS API 合并
            ));
        }
        return items;
    }

    /** Parse RPT_*F10_FN_GMAININDICATOR (CN/US/HK stocks). */
    private List<FinIndicator> parseGmain(JsonObject root) {
        if (root == null) return List.of();
        JsonObject result = root.getObject("result");
        if (result == null) return List.of();
        JsonArray data = result.getArray("data");
        if (data == null) return List.of();
        List<FinIndicator> items = new ArrayList<>();
        for (int i = 0; i < Math.min(data.size(), 20); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            // 净利率: API返回0时用np/rev推算（东财数据源常缺此字段）
            Double netMarginRaw = dbl(r, "NET_PROFIT_RATIO");
            if (netMarginRaw == null || netMarginRaw == 0.0) {
                Double rev = dbl(r, "OPERATE_INCOME");
                Double np = dbl(r, "PARENT_HOLDER_NETPROFIT");
                if (rev != null && rev > 0 && np != null) netMarginRaw = np / rev * 100;
            }
            items.add(new FinIndicator(
                r.getString("REPORT_DATE"), r.getString("REPORT_TYPE"),
                dbl(r, "OPERATE_INCOME"), dbl(r, "OPERATE_INCOME_YOY"),
                dbl(r, "PARENT_HOLDER_NETPROFIT"), dbl(r, "PARENT_HOLDER_NETPROFIT_YOY"),
                dbl(r, "GROSS_PROFIT_RATIO"), netMarginRaw,
                dbl(r, "ROE_AVG"), dbl(r, "ROA"),
                dbl(r, "BASIC_EPS"), dbl(r, "BPS"),
                dbl(r, "DEBT_ASSET_RATIO"), dbl(r, "CURRENT_RATIO"),
                null,  // US/HK 无 MGJYXJJE
                null, null  // totalAssets/totalEquity (US/HK API 另有 endpoint)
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
