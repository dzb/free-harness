package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Client for Infoway financial data API (data.infoway.io).
 *
 * <p>Provides structured financial indicators (PE, PB, ROE, revenue, profit, etc.)
 * and market sentiment data. Requires INFOWAY_API_KEY env/sysprop.
 * Graceful degradation: returns empty list when API key is missing or API is unreachable.
 *
 * @see <a href="https://docs.infoway.io">Infoway API Docs</a>
 */
public final class InfowayClient {

    private static final String BASE_URL = "https://data.infoway.io";
    private static final Logger LOG = LoggerFactory.getLogger(InfowayClient.class);

    private final HttpClient http;
    private final String apiKey;

    @Inject
    public InfowayClient(@Value("${INFOWAY_API_KEY:}") String apiKey) {
        this.http = DataUtils.HTTP;
        this.apiKey = apiKey;
    }

    /** Check whether the API key is configured. */
    public boolean isAvailable() {
        return apiKey != null && !apiKey.isBlank();
    }

    /**
     * Financial statistics (PE, PB, ROE, market cap, etc.) for a stock.
     *
     * @param code   stock code, e.g. "600519", "AAPL", "00700"
     * @param market CN/US/HK
     * @return map of metric name → (value, ttmValue)
     */
    public Map<String, StatEntry> fetchStatistics(StockIdentity stock)
            throws IOException, InterruptedException {
        String code = stock.code(); Market market = stock.market();
        if (!isAvailable()) return Map.of();
        String symbol = toSymbol(code, market);
        String type = toType(market);
        String url = BASE_URL + "/common/basic/financial/statistics"
            + "?symbol=" + URLEncoder.encode(symbol, StandardCharsets.UTF_8)
            + "&type=" + type;
        return parseStats(fetchJson(url));
    }

    /**
     * Income statement data (revenue, net profit, etc.).
     *
     * @return list of period records, newest first
     */
    public List<IncomeRecord> fetchIncomeStatement(StockIdentity stock)
            throws IOException, InterruptedException {
        String code = stock.code(); Market market = stock.market();
        if (!isAvailable()) return List.of();
        String symbol = toSymbol(code, market);
        String type = toType(market);
        String url = BASE_URL + "/common/basic/financial/income_statement"
            + "?symbol=" + URLEncoder.encode(symbol, StandardCharsets.UTF_8)
            + "&type=" + type + "&period_type=fq";
        return parseIncome(fetchJson(url));
    }

    /**
     * Market temperature and sentiment (0-100).
     *
     * @param market CN/US/HK
     * @return temperature record, or null
     */
    public MarketTemperature fetchMarketTemperature(Market market)
            throws IOException, InterruptedException {
        if (!isAvailable()) return null;
        String mkt = switch (market) {
            case CN -> "CN";
            case US -> "US";
            case HK -> "HK";
        };
        String url = BASE_URL + "/common/v2/basic/market/temperature?market=" + mkt;
        return parseTemperature(fetchJson(url));
    }

    /**
     * Leading industries for a market (top N).
     */
    public List<IndustryLeader> fetchLeadingIndustries(Market market, int limit)
            throws IOException, InterruptedException {
        if (!isAvailable()) return List.of();
        String mkt = switch (market) {
            case CN -> "CN";
            case US -> "US";
            case HK -> "HK";
        };
        String url = BASE_URL + "/common/v2/basic/market/leaders/" + mkt + "?limit=" + limit;
        return parseLeaders(fetchJson(url));
    }

    // ── Request helpers ──────────────────────────────────────

    private JsonObject fetchJson(String url) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("apiKey", apiKey)
            .header("Accept", "application/json")
            .timeout(Duration.ofSeconds(10))
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            LOG.warn("Infoway returned {} for {}", resp.statusCode(), url);
            return null;
        }
        return JsonUtils.parseObject(resp.body());
    }

    // ── Parsers ──────────────────────────────────────────────

    private Map<String, StatEntry> parseStats(JsonObject root) {
        if (root == null) return Map.of();
        var data = root.getArray("data");
        if (data == null || data.isEmpty()) return Map.of();
        var map = new LinkedHashMap<String, StatEntry>();
        for (int i = 0; i < data.size(); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            String id = r.getString("itemId");
            if (id == null) continue;
            map.put(id, new StatEntry(
                dbl(r, "itemValue"),
                dbl(r, "ttmStr")
            ));
        }
        return map;
    }

    private List<IncomeRecord> parseIncome(JsonObject root) {
        if (root == null) return List.of();
        var data = root.getArray("data");
        if (data == null) return List.of();
        var list = new ArrayList<IncomeRecord>();
        for (int i = 0; i < data.size(); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            list.add(new IncomeRecord(
                r.getString("periodDate"),
                dbl(r, "total_revenue"),
                dbl(r, "cost_of_revenue"),
                dbl(r, "gross_profit"),
                dbl(r, "operating_income"),
                dbl(r, "net_income")
            ));
        }
        return list;
    }

    private MarketTemperature parseTemperature(JsonObject root) {
        if (root == null) return null;
        var data = root.getArray("data");
        if (data == null || data.isEmpty()) return null;
        JsonObject r = data.getObject(0);
        if (r == null) return null;
        return new MarketTemperature(
            dbl(r, "temperature"),
            r.getString("market"),
            r.getString("assessment")
        );
    }

    private List<IndustryLeader> parseLeaders(JsonObject root) {
        if (root == null) return List.of();
        var data = root.getArray("data");
        if (data == null) return List.of();
        var list = new ArrayList<IndustryLeader>();
        for (int i = 0; i < data.size(); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            list.add(new IndustryLeader(
                r.getString("industryName"),
                dbl(r, "changePercent"),
                dbl(r, "leaderChangePercent"),
                r.getString("leaderStock")
            ));
        }
        return list;
    }

    // ── Data types ───────────────────────────────────────────

    /** A single statistics metric. */
    public record StatEntry(Double value, Double ttm) {
        @Override public String toString() {
            String v = value != null ? String.format("%.2f", value) : "-";
            String t = ttm != null ? String.format("%.2f", ttm) : "-";
            return "v=" + v + " ttm=" + t;
        }
    }

    /** Income statement for one period. */
    public record IncomeRecord(String periodDate, Double totalRevenue, Double costOfRevenue,
                                Double grossProfit, Double operatingIncome, Double netIncome) {}

    /** Market temperature (0-100). */
    public record MarketTemperature(Double temperature, String market, String assessment) {}

    /** Leading industry info. */
    public record IndustryLeader(String industryName, Double changePercent,
                                  Double leaderChangePercent, String leaderStock) {}

    // ── Formatting ───────────────────────────────────────────

    /** Extract a single stat value as Optional, for H2 patch path. */
    public static java.util.Optional<Double> statValue(Map<String, StatEntry> stats, String key) {
        var e = stats.get(key);
        return e != null && e.value() != null ? java.util.Optional.of(e.value()) : java.util.Optional.empty();
    }

    /** Format statistics as LLM-friendly text. */
    public static String formatStats(Map<String, StatEntry> stats) {
        if (stats == null || stats.isEmpty()) return "";
        var sb = new StringBuilder("=== Infoway 关键估值指标 ===\n");
        appendStat(sb, stats, "market_cap", "总市值");
        appendStat(sb, stats, "pe_ratio", "市盈率(PE)");
        appendStat(sb, stats, "pb_ratio", "市净率(PB)");
        appendStat(sb, stats, "ps_ratio", "市销率(PS)");
        appendStat(sb, stats, "roe", "ROE");
        appendStat(sb, stats, "gross_margin", "毛利率");
        appendStat(sb, stats, "net_margin", "净利率");
        appendStat(sb, stats, "debt_to_asset", "资产负债率");
        appendStat(sb, stats, "current_ratio", "流动比率");
        return sb.toString();
    }

    /** Format income statement as LLM-friendly text. */
    public static String formatIncome(List<IncomeRecord> records) {
        if (records == null || records.isEmpty()) return "";
        var sb = new StringBuilder("=== Infoway 利润表 (最近" + records.size() + "期) ===\n");
        sb.append("报告期 | 营收 | 毛利润 | 营业利润 | 净利润\n");
        for (var r : records) {
            sb.append(r.periodDate()).append(" | ")
              .append(fmt(r.totalRevenue())).append(" | ")
              .append(fmt(r.grossProfit())).append(" | ")
              .append(fmt(r.operatingIncome())).append(" | ")
              .append(fmt(r.netIncome())).append("\n");
        }
        return sb.toString();
    }

    private static void appendStat(StringBuilder sb, Map<String, StatEntry> stats,
                                    String key, String label) {
        var e = stats.get(key);
        if (e == null || e.value() == null) return;
        sb.append(label).append(": ").append(String.format("%.2f", e.value()));
        if (e.ttm() != null) sb.append(" (TTM: ").append(String.format("%.2f", e.ttm())).append(")");
        sb.append("\n");
    }

    // ── Helpers ──────────────────────────────────────────────

    private static String toSymbol(String code, Market market) {
        return switch (market) {
            case CN -> code + (code.startsWith("6") ? ".SH" : ".SZ");
            case US -> code + ".US";
            case HK -> code + ".HK";
        };
    }

    private static String toType(Market market) {
        return switch (market) {
            case CN -> "STOCK_CN";
            case US -> "STOCK_US";
            case HK -> "STOCK_HK";
        };
    }

    private static Double dbl(JsonObject obj, String key) {
        Object v = obj.get(key);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return null; }
    }

    private static String fmt(Double v) {
        if (v == null) return "-";
        if (Math.abs(v) >= 1e8) return String.format("%.2f亿", v / 1e8);
        if (Math.abs(v) >= 1e4) return String.format("%.2f万", v / 1e4);
        return String.format("%.2f", v);
    }
}
