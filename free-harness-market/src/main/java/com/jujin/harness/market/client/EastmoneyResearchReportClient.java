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
 * 东方财富研报元数据（reportapi.eastmoney.com）。
 *
 * <p>只取**元数据**：标题、机构、分析师、评级、预测 EPS/PE、发布日期与 PDF 链接；
 * 不下载/不落库券商 PDF 全文（版权与体积都不适合共享数据池）。
 *
 * <p>接口是未公开契约：beginTime/endTime 必填；字段名可能调整，解析按多别名兜底；
 * 响应可能被 JSONP 包裹，解析前剥离外层。限流 1s/次，避免触发风控。
 */
public final class EastmoneyResearchReportClient {

    private static final String URL = "https://reportapi.eastmoney.com/report/list";
    private static final String REFERER = "https://data.eastmoney.com/report/";
    private static final IntervalRateLimiter LIMITER =
        new IntervalRateLimiter("ResearchReportRateLimiter", 1000, 200) {};

    private final HttpClientFacade http;

    @com.jujin.freeway.ioc.annotation.Inject
    public EastmoneyResearchReportClient(HttpClientFacade http) { this.http = http; }

    /** 单条研报元数据。 */
    public record Report(String infoCode, String code, String title, String org, String analysts,
                         String rating, String ratingChange, LocalDate publishDate, String industry,
                         Double epsThisYear, Double peThisYear, Double epsNextYear, Double peNextYear,
                         String pdfUrl, String source) {}

    public List<Report> fetch(String code, LocalDate from, LocalDate to, int max)
            throws IOException, InterruptedException {
        int size = Math.max(1, Math.min(200, max));
        String query = "code=" + enc(code)
            + "&qType=0&pageSize=" + size + "&pageNo=1"
            + "&beginTime=" + enc(from.toString()) + "&endTime=" + enc(to.toString())
            + "&fields=&rcode=&p=1&pageNum=1&pageNumber=1"
            + "&source=WEB&client=WEB";
        var req = HttpRequest.newBuilder()
            .uri(URI.create(URL + "?" + query))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", REFERER)
            .GET().build();
        LIMITER.acquire();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IOException("eastmoney report HTTP " + resp.statusCode());
        }
        return parse(code, resp.body());
    }

    /** 解析（包内可见，便于用样本 JSON 做契约测试）。 */
    static List<Report> parse(String code, String raw) {
        var out = new ArrayList<Report>();
        if (raw == null || raw.isBlank()) return out;
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) return out;
        JsonObject root;
        try {
            root = JsonUtils.parseObject(raw.substring(start, end + 1));
        } catch (Exception e) {
            return out;
        }
        if (root == null) return out;
        JsonArray arr = root.getArray("data");
        if (arr == null && root.getObject("result") != null) {
            arr = root.getObject("result").getArray("data");
        }
        if (arr == null) return out;
        for (int i = 0; i < arr.size(); i++) {
            JsonObject o = arr.getObject(i);
            if (o == null) continue;
            String infoCode = str(o, "infoCode");
            if (infoCode == null || infoCode.isBlank()) continue;
            String stockCode = str(o, "stockCode");
            String pdf = "https://pdf.dfcfw.com/pdf/H3_" + infoCode + "_1.pdf";
            out.add(new Report(
                infoCode,
                stockCode != null && !stockCode.isBlank() ? stockCode : code,
                str(o, "title"),
                first(o, "orgSName", "orgName"),
                first(o, "researcher", "author"),
                first(o, "emRatingName", "sRatingName"),
                ratingChange(o),
                date(str(o, "publishDate")),
                first(o, "industryName", "indvInduName", "emIndustryName"),
                dbl(o, "predictThisYearEps"),
                dbl(o, "predictThisYearPe"),
                dbl(o, "predictNextYearEps"),
                dbl(o, "predictNextYearPe"),
                pdf,
                "eastmoney-report"));
        }
        return out;
    }

    /** 评级变动用"当前 vs 上次评级名"如实表达，不猜数字编码含义。 */
    private static String ratingChange(JsonObject o) {
        String current = first(o, "emRatingName", "sRatingName");
        String last = first(o, "lastEmRatingName", "lastSRatingName");
        if (current == null || last == null) return null;
        if (current.equals(last)) return "维持";
        return "由 " + last + " 调整为 " + current;
    }

    private static String enc(String v) {
        return URLEncoder.encode(v != null ? v : "", StandardCharsets.UTF_8);
    }

    private static String str(JsonObject o, String k) {
        Object v = o.get(k);
        return v != null ? String.valueOf(v) : null;
    }

    private static String first(JsonObject o, String... keys) {
        for (String k : keys) {
            String v = str(o, k);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static Double dbl(JsonObject o, String k) {
        try { return o.getDouble(k); } catch (Exception e) { return null; }
    }

    private static LocalDate date(String s) {
        if (s == null || s.length() < 10) return null;
        try { return LocalDate.parse(s.substring(0, 10)); } catch (Exception e) { return null; }
    }
}
