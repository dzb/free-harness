package com.jujin.harness.market.client;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.AgentHttpClient;
import com.jujin.harness.market.Market;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fetches financial news articles for stock sentiment analysis.
 * A 股新闻：东财搜索 API（港股/美股的 Yahoo RSS 通道已随多市场支持移除）。
 * Zero auth required. Graceful degradation on failure.
 */
public final class NewsClient {

    private static final String EASTMONEY_SEARCH =
        "https://search-api-web.eastmoney.com/search/jsonp";
    /** JSONP callback wrapper: jQuery123456...({...}) */
    private static final Pattern JSONP = Pattern.compile("\\w+\\((.+)\\)", Pattern.DOTALL);

    /**
     * 单次抓取的新闻条数上限。过去 10 条仅覆盖 ~3 天，无法满足 NEWS_CYCLE（7 天）
     * 新鲜度回溯；50 条约覆盖 2 周，供 news 缓存与诊断上下文使用。
     */
    private static final int MAX_ARTICLES = 50;

    private static final Logger LOG = LoggerFactory.getLogger(NewsClient.class);

        private final com.jujin.harness.market.http.AgentHttpClient http;

    public NewsClient() {
        this(com.jujin.harness.market.http.AgentHttpClient.defaultInstance());
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public NewsClient(com.jujin.harness.market.http.AgentHttpClient http) {
        this.http = http;
    }

    /** A single news article. */
    public record NewsArticle(
        String title,
        String summary,
        String source,
        LocalDate date,
        String url
    ) {}

    // ═══════════════════════════════════════════════════════════════
    // Public API
    // ═══════════════════════════════════════════════════════════════

    /**
     * Fetch recent news articles for a stock.
     * @param code   Normalized stock code (e.g. "600519", "AAPL", "00700")
     * @param name   Stock name for search keywords (e.g. "贵州茅台")
     * @param market Target market
     * @return List of news articles (up to 10), may be empty on failure
     */
    public List<NewsArticle> fetch(String code, String name, Market market) {
        return search(defaultQuery(code, name), market);
    }

    /** Fetch news within a date range (for backtest news cache backfill). */
    public List<NewsArticle> fetchRange(String code, String name, Market market,
                                         LocalDate fromDate, LocalDate toDate) {
        return search(defaultQuery(code, name), market, fromDate, toDate);
    }

    /** Fetch a specific page of search results (for backfill). */
    public List<NewsArticle> fetchPage(String code, Market market, int page, int pageSize)
        throws IOException {
        String query = code;
        String param = String.format(
            "{\"uid\":\"\",\"keyword\":\"%s\",\"type\":[\"cmsArticleWebOld\"]," +
            "\"client\":\"web\",\"clientType\":\"web\",\"page\":%d,\"pageSize\":%d}",
            query, page, pageSize);
        return parseEastMoneyResult(fetchEastMoneyJson(param));
    }

    private String fetchEastMoneyJson(String param) throws IOException {
        String url = EASTMONEY_SEARCH + "?cb=jQuery&param="
            + URLEncoder.encode(param, StandardCharsets.UTF_8);
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://so.eastmoney.com/")
            .GET().build();
        try {
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Matcher m = JSONP.matcher(resp.body());
            return m.find() ? m.group(1) : "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    private List<NewsArticle> parseEastMoneyResult(String json) {
        JsonObject root = JsonUtils.parseObject(json);
        if (root == null) return List.of();
        Integer status = root.getInt("code");
        if (status == null || status != 0) return List.of();
        JsonObject result = root.getObject("result");
        if (result == null) return List.of();
        JsonArray articles = result.getArray("cmsArticleWebOld");
        if (articles == null || articles.size() == 0) return List.of();
        var results = new ArrayList<NewsArticle>();
        int n = Math.min(articles.size(), 20);
        for (int i = 0; i < n; i++) {
            JsonObject a = articles.getObject(i);
            if (a == null) continue;
            String title = stripHtml(nvs(a, "title"));
            String summary = stripHtml(nvs(a, "content"));
            if (summary.length() > 300) summary = summary.substring(0, 300) + "...";
            String source = nvs(a, "mediaName");
            String dateStr = nvs(a, "date");
            String url2 = nvs(a, "url");
            LocalDate date = parseDate(dateStr);
            if (!title.isBlank()) results.add(new NewsArticle(title, summary, source, date, url2));
        }
        return results;
    }

    /**
     * Keep only articles within the last N days.
     */
    private static List<NewsArticle> filterFresh(List<NewsArticle> articles, int maxDays) {
        var cutoff = LocalDate.now().minusDays(maxDays);
        return articles.stream()
                .filter(a -> a.date() == null || !a.date().isBefore(cutoff))
                .toList();
    }

    /** Build a default search query from code + name, filtering XD/ST prefixes. */
    private static String defaultQuery(String code, String name) {
        if (name != null && !name.isBlank() && !name.startsWith("XD")
            && !name.startsWith("N") && !name.startsWith("ST")
            && !name.startsWith("DR")) {
            return name + " " + code;
        }
        return code;
    }

    // ═══════════════════════════════════════════════════════════════
    // East Money (CN / A-shares)
    // ═══════════════════════════════════════════════════════════════

    /** Try multiple date formats; return null on failure. */
    private static LocalDate parseDate(String s) {
        if (s == null || s.isBlank()) return null;

        // Date-time with space: "2026-06-26 10:41:00"
        if (s.contains(" ") && !s.contains(",")) {
            s = s.substring(0, s.indexOf(' '));
        }
        // ISO instant: "2026-06-25T10:30:00Z"
        if (s.contains("T")) {
            s = s.substring(0, s.indexOf('T'));
        }

        for (DateTimeFormatter fmt : List.of(
            DateTimeFormatter.ISO_LOCAL_DATE,          // 2026-06-25
            DateTimeFormatter.ofPattern("yyyy/MM/dd"), // 2026/06/25
            DateTimeFormatter.ofPattern("yyyyMMdd"),     // 20260625
            DateTimeFormatter.ofPattern("MM/dd/yyyy")    // 06/25/2026
        )) {
            try {
                return LocalDate.parse(s, fmt);
            } catch (DateTimeParseException ignored) {}
        }
        // RFC 2822: "Fri, 26 Jun 2026 05:05:49 +0000"
        try {
            return LocalDate.parse(s.substring(5, 16),
                DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH));
        } catch (Exception e) {
            LOG.warn("Failed to parse RFC 2822 date: {}", e.getMessage());
        }
        return null;
    }

    /**
     * Targeted search with a free-text query. Each analyst role can use
     * different keywords to get role-specific news (e.g. "白酒 政策 监管").
     */
    public List<NewsArticle> search(String query, Market market) {
        return search(query, market, null, null);
    }

    /** Search with optional date range (for backtest point-in-time replay). */
    public List<NewsArticle> search(String query, Market market, LocalDate fromDate, LocalDate toDate) {
        if (query == null || query.isBlank()) return List.of();
        try {
            var results = searchEastMoney(query, fromDate, toDate);
            return filterFresh(results, 60);
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Search East Money with optional date range. */
    private List<NewsArticle> searchEastMoney(String query, LocalDate fromDate, LocalDate toDate)
        throws IOException, InterruptedException {
        String dateFilter = "";
        if (fromDate != null && toDate != null)
            dateFilter = ",\"startDate\":\"" + fromDate + "\",\"endDate\":\"" + toDate + "\"";
        String param = String.format(
            "{\"uid\":\"\",\"keyword\":\"%s\",\"type\":[\"cmsArticleWebOld\"]," +
            "\"client\":\"web\",\"clientType\":\"web\",\"page\":1,\"pageSize\":50%s}",
            query, dateFilter);
        var all = parseEastMoneyResult(fetchEastMoneyJson(param));
        return all.size() > MAX_ARTICLES ? all.subList(0, MAX_ARTICLES) : all;
    }

    // ═══════════════════════════════════════════════════════════════
    // East Money Guba (股吧) — retail sentiment
    // ═══════════════════════════════════════════════════════════════

    private static final String GUBA_URL =
        "https://searchapi.eastmoney.com/bussiness/Web/GetCMSSearchResult";

    /** Format Guba posts as sentiment context. */
    public static String formatGuba(List<NewsArticle> posts) {
        if (posts.isEmpty()) return "暂无股吧热帖。";
        StringBuilder sb = new StringBuilder("散户情绪 (东方财富股吧):\n");
        for (int i = 0; i < Math.min(posts.size(), 8); i++) {
            var p = posts.get(i);
            sb.append("  ").append(i + 1).append(". ").append(p.title()).append("\n");
            if (p.summary() != null && !p.summary().isBlank())
                sb.append("     ").append(p.summary()).append("\n");
        }
        return sb.toString();
    }

    // ═══════════════════════════════════════════════════════════════
    // Formatting
    // ═══════════════════════════════════════════════════════════════

    /** Format articles into a concise text block for LLM input. */
    public static String formatArticles(List<NewsArticle> articles) {
        if (articles == null || articles.isEmpty()) return "暂无相关新闻。";
        StringBuilder sb = new StringBuilder();
        sb.append("近期相关新闻（来源: 东方财富/雅虎财经）:\n");
        int n = Math.min(articles.size(), 10);
        for (int i = 0; i < n; i++) {
            var a = articles.get(i);
            sb.append(i + 1).append(". [").append(nvl(a.source(), "未知来源"))
              .append("] ").append(str(a.date() != null ? a.date() : LocalDate.now()))
              .append(" ").append(nvl(a.title(), "")).append("\n");
            if (a.summary() != null && !a.summary().isBlank()) {
                sb.append("   ").append(a.summary()).append("\n");
            }
        }
        return sb.toString();
    }

    // ── helpers ──────────────────────────────────────────────

    /** Convert any value to String. Null → "". */
    private static String str(Object v) {
        return v != null ? v.toString() : "";
    }

    /** Return s if non-blank, otherwise stringify fallback. */
    private static String nvl(String s, Object fallback) {
        if (s != null && !s.isBlank()) return s;
        return str(fallback);
    }

    private static String nvs(JsonObject obj, String key) {
        if (obj == null) return "";
        String v = obj.getString(key);
        return v != null ? v.strip() : "";
    }

    /** Strip HTML tags and entities like &lt;em&gt; from text. */
    private static String stripHtml(String s) {
        if (s == null || s.isBlank()) return "";
        return s.replaceAll("<[^>]+>", "")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#039;", "'")
                .strip();
    }

    /** Fetch Guba posts for retail sentiment analysis (CN only). */
    public List<NewsArticle> fetchGuba(String code, String name) throws IOException, InterruptedException {
        String query = (name != null && !name.isBlank()) ? name : code;
        String param = String.format(
            "{\"uid\":\"\",\"keyword\":\"%s\",\"type\":[\"guba\"],\"client\":\"web\"," +
            "\"clientType\":\"web\",\"page\":1,\"pageSize\":%d}", query, MAX_ARTICLES);
        String url = GUBA_URL + "?cb=jQuery&param=" +
            URLEncoder.encode(param, StandardCharsets.UTF_8);

        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://guba.eastmoney.com/").GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) return List.of();

        String body = resp.body();
        java.util.regex.Matcher m = JSONP.matcher(body);
        if (!m.find()) return List.of();
        JsonObject root = JsonUtils.parseObject(m.group(1));
        if (root == null) return List.of();
        JsonObject result = root.getObject("result");
        if (result == null) return List.of();
        JsonArray articles = result.getArray("guba");
        if (articles == null || articles.size() == 0) return List.of();

        List<NewsArticle> results = new ArrayList<>();
        int n = Math.min(articles.size(), MAX_ARTICLES);
        for (int i = 0; i < n; i++) {
            JsonObject a = articles.getObject(i);
            if (a == null) continue;
            String title = stripHtml(nvs(a, "title"));
            String summary = stripHtml(nvs(a, "content"));
            if (summary.length() > 200) summary = summary.substring(0, 200) + "...";
            String source = "股吧";
            LocalDate date = parseDate(nvs(a, "date"));
            if (!title.isBlank()) results.add(new NewsArticle(title, summary, source, date, ""));
        }
        return results;
    }
}
