package com.jujin.harness.market.client;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.HttpClientFacade;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 东方财富宏观核心序列 — 市场级数据，不按股票。
 *
 * <p>字段映射**显式写死**（不按中文名模糊匹配）：社区出现过 M2 同比被错读成 M0 环比的
 * 事故。每个序列对应的 reportName/取值列如下：
 * <ul>
 *   <li>cpi → RPT_ECONOMY_CPI: value/yoy=NATIONAL_SAME，mom=NATIONAL_SEQUENTIAL</li>
 *   <li>ppi → RPT_ECONOMY_PPI: value/yoy=BASE_SAME</li>
 *   <li>pmi → RPT_ECONOMY_PMI: value=MAKE_INDEX（指数）</li>
 *   <li>pmi_nonmanufacturing → RPT_ECONOMY_PMI: value=NMAKE_INDEX（指数）</li>
 *   <li>gdp → RPT_ECONOMY_GDP: value/yoy=SUM_SAME（累计同比），期间=季度</li>
 *   <li>m2 → RPT_ECONOMY_CURRENCY_SUPPLY: value=BASIC_CURRENCY（亿元），
 *       yoy=BASIC_CURRENCY_SAME，mom=BASIC_CURRENCY_SEQUENTIAL</li>
 * </ul>
 *
 * <p>REPORT_DATE 是月初；月度序列归一到 {@code yyyy-MM}，GDP 归一到 {@code yyyy-Qn}。
 */
public final class EastmoneyMacroClient {

    private static final String[] HOSTS = {
        "https://datacenter-web.eastmoney.com",
        "https://datacenter.eastmoney.com"
    };
    private static final String PATH = "/api/data/v1/get";
    private static final IntervalRateLimiter LIMITER =
        new IntervalRateLimiter("MacroRateLimiter", 1200, 200) {};

    /** 序列定义。 */
    public record SeriesDef(String id, String label, String unit, String reportName) {}

    private static final Map<String, SeriesDef> DEFS = defs();

    private static Map<String, SeriesDef> defs() {
        var m = new LinkedHashMap<String, SeriesDef>();
        m.put("cpi", new SeriesDef("cpi", "CPI 当月同比", "%", "RPT_ECONOMY_CPI"));
        m.put("ppi", new SeriesDef("ppi", "PPI 当月同比", "%", "RPT_ECONOMY_PPI"));
        m.put("pmi", new SeriesDef("pmi", "制造业 PMI", "指数", "RPT_ECONOMY_PMI"));
        m.put("pmi_nonmanufacturing", new SeriesDef("pmi_nonmanufacturing",
            "非制造业 PMI", "指数", "RPT_ECONOMY_PMI"));
        m.put("gdp", new SeriesDef("gdp", "GDP 累计同比", "%", "RPT_ECONOMY_GDP"));
        m.put("m2", new SeriesDef("m2", "M2 余额", "亿元", "RPT_ECONOMY_CURRENCY_SUPPLY"));
        return java.util.Collections.unmodifiableMap(m);
    }

    public static List<String> seriesIds() { return List.copyOf(DEFS.keySet()); }

    public static SeriesDef def(String id) { return DEFS.get(id); }

    /** 单点。value 是序列口径值；yoy/mom 仅在有该口径时非空。 */
    public record Point(String series, String period, Double value, Double yoy, Double mom,
                        String unit, String source) {}

    private final HttpClientFacade http;

    @com.jujin.freeway.ioc.annotation.Inject
    public EastmoneyMacroClient(HttpClientFacade http) { this.http = http; }

    public List<Point> fetch(String seriesId, int limit) throws IOException, InterruptedException {
        SeriesDef def = DEFS.get(seriesId);
        if (def == null) throw new IllegalArgumentException("未知宏观序列: " + seriesId);
        int size = Math.max(1, Math.min(120, limit));
        String query = "reportName=" + def.reportName()
            + "&columns=ALL&pageNumber=1&pageSize=" + size
            + "&sortColumns=REPORT_DATE&sortTypes=-1&source=WEB&client=WEB";
        IOException last = null;
        for (String host : HOSTS) {
            try {
                LIMITER.acquire();
                var req = HttpRequest.newBuilder()
                    .uri(URI.create(host + PATH + "?" + query))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", DataUtils.UA)
                    .header("Referer", "https://data.eastmoney.com/")
                    .GET().build();
                var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200) {
                    last = new IOException("HTTP " + resp.statusCode());
                    continue;
                }
                return parse(seriesId, resp.body());
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("macro host unavailable");
    }

    /** 解析响应（包内可见，契约测试用）。 */
    static List<Point> parse(String seriesId, String raw) {
        var out = new ArrayList<Point>();
        if (raw == null || raw.isBlank()) return out;
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) return out;
        JsonObject root;
        try { root = JsonUtils.parseObject(raw.substring(start, end + 1)); }
        catch (Exception e) { return out; }
        if (root == null) return out;
        JsonObject result = root.getObject("result");
        JsonArray data = result != null ? result.getArray("data") : null;
        if (data == null) return out;
        var def = DEFS.get(seriesId);
        if (def == null) return out;
        for (int i = 0; i < data.size(); i++) {
            JsonObject o = data.getObject(i);
            if (o == null) continue;
            String period = period(seriesId, o);
            if (period == null) continue;
            Double value;
            Double yoy = null;
            Double mom = null;
            switch (seriesId) {
                case "cpi" -> {
                    value = dbl(o, "NATIONAL_SAME");
                    yoy = value;
                    mom = dbl(o, "NATIONAL_SEQUENTIAL");
                }
                case "ppi" -> {
                    value = dbl(o, "BASE_SAME");
                    yoy = value;
                }
                case "pmi" -> value = dbl(o, "MAKE_INDEX");
                case "pmi_nonmanufacturing" -> value = dbl(o, "NMAKE_INDEX");
                case "gdp" -> {
                    value = dbl(o, "SUM_SAME");
                    yoy = value;
                }
                case "m2" -> {
                    value = dbl(o, "BASIC_CURRENCY");
                    yoy = dbl(o, "BASIC_CURRENCY_SAME");
                    mom = dbl(o, "BASIC_CURRENCY_SEQUENTIAL");
                }
                default -> value = null;
            }
            if (value == null) continue;
            out.add(new Point(seriesId, period, value, yoy, mom, def.unit(),
                "eastmoney-macro"));
        }
        return out;
    }

    private static String period(String seriesId, JsonObject o) {
        String date = str(o, "REPORT_DATE");
        if (date == null || date.length() < 10) return null;
        LocalDate d;
        try { d = LocalDate.parse(date.substring(0, 10)); } catch (Exception e) { return null; }
        if ("gdp".equals(seriesId)) {
            int q = (d.getMonthValue() - 1) / 3 + 1;
            return d.getYear() + "-Q" + q;
        }
        return String.format("%04d-%02d", d.getYear(), d.getMonthValue());
    }

    private static String str(JsonObject o, String k) {
        Object v = o.get(k);
        return v != null ? String.valueOf(v) : null;
    }

    private static Double dbl(JsonObject o, String k) {
        try { return o.getDouble(k); } catch (Exception e) { return null; }
    }
}
