package com.jujin.agent.data;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Routes searches to optimal sources per analyst role, deduplicates
 * across sources, filters by freshness, and returns ranked results.
 *
 * <p>Source routing logic:
 * <ul>
 *   <li>Sentiment → Xueqiu + East Money (retail sentiment)</li>
 *   <li>News → Cailian Press (fastest) + East Money</li>
 *   <li>Policy → East Money (broad coverage)</li>
 *   <li>Lockup → East Money</li>
 *   <li>HotMoney → East Money</li>
 *   <li>Fundamentals → Cailian + East Money</li>
 *   <li>Manager → all sources</li>
 * </ul>
 */
public final class SearchRouter {

    private static final Logger LOG = LoggerFactory.getLogger(SearchRouter.class);

    private final NewsClient newsClient;
    private final XueqiuClient xueqiuClient;

    @com.jujin.freeway.ioc.annotation.Inject
    public SearchRouter(NewsClient newsClient, XueqiuClient xueqiuClient) {
        this.newsClient = newsClient;
        this.xueqiuClient = xueqiuClient;
    }

    /**
     * Route a search to the right source mix based on the analyst role,
     * then filter by freshness (default 7 days) and deduplicate.
     */
    public SearchResult search(String query, String role, Market market, int maxDays) {
        List<NewsClient.NewsArticle> allArticles = new ArrayList<>();

        switch (role) {
            case "sentiment" -> {
                // Retail sentiment: Xueqiu first, East Money supplement
                fetchXueqiu(query, allArticles);
                fetchEastMoney(query, market, allArticles);
            }
            case "news" -> {
                // News: East Money + Xueqiu for breadth
                fetchEastMoney(query, market, allArticles);
                fetchXueqiu(query, allArticles);
            }
            case "policy", "lockup", "hotMoney" -> {
                // A-share specific: East Money has best coverage
                fetchEastMoney(query, market, allArticles);
            }
            case "fundamentals" -> {
                // Broad: East Money + Xueqiu
                fetchEastMoney(query, market, allArticles);
                fetchXueqiu(query, allArticles);
            }
            default -> {
                // Manager / others: all sources
                fetchEastMoney(query, market, allArticles);
                fetchXueqiu(query, allArticles);
            }
        }

        // Deduplicate by title similarity
        List<NewsClient.NewsArticle> deduped = deduplicate(allArticles);
        // Filter by freshness
        List<NewsClient.NewsArticle> fresh = filterFresh(deduped, maxDays);
        // Truncate to top 10
        List<NewsClient.NewsArticle> top = fresh.size() > 10
            ? fresh.subList(0, 10) : fresh;

        LOG.debug("Search route={} query='{}' raw={} deduped={} fresh={} top={}",
            role, query, allArticles.size(), deduped.size(), fresh.size(), top.size());

        return new SearchResult(top, allArticles.size(), deduped.size(), fresh.size());
    }

    /** Result wrapper with dedup/freshness stats. */
    public record SearchResult(
        List<NewsClient.NewsArticle> articles, // top 10 fresh deduped
        int rawCount, int dedupedCount, int freshCount
    ) {}

    /** Format search results as structured text for LLM input. */
    public static String format(SearchResult result) {
        if (result == null || result.articles().isEmpty())
            return "暂无相关新闻。";
        var sb = new StringBuilder();
        sb.append("近期相关新闻 (时效范围: 最近7天):\n");
        int i = 1;
        for (var a : result.articles()) {
            sb.append(i++).append(". [").append(a.source()).append("] ");
            if (a.date() != null) sb.append(a.date()).append(" ");
            sb.append(a.title()).append("\n");
            if (a.summary() != null && !a.summary().isBlank())
                sb.append("   ").append(truncate(a.summary(), 200)).append("\n");
        }
        if (result.rawCount() > result.articles().size())
            sb.append("(共获取 ").append(result.rawCount()).append(" 条，去重后保留 ")
              .append(result.articles().size()).append(" 条)\n");
        return sb.toString();
    }

    // ── source fetchers ──────────────────────────────────────

    private void fetchEastMoney(String query, Market market,
                                 List<NewsClient.NewsArticle> out) {
        try {
            out.addAll(newsClient.search(query, market));
        } catch (Exception e) { /* best-effort */ }
    }

    private void fetchXueqiu(String query, List<NewsClient.NewsArticle> out) {
        try {
            var posts = xueqiuClient.search(query);
            for (var p : posts) {
                out.add(new NewsClient.NewsArticle(
                    p.title(), truncate(p.text(), 300), "雪球",
                    parseISODate(p.date()), ""));
            }
        } catch (Exception e) { /* best-effort */ }
    }

    private static LocalDate parseISODate(String s) {
        if (s == null || s.isBlank()) return null;
        try { return LocalDate.parse(s.substring(0, 10)); } catch (Exception e) { return null; }
    }

    // ── dedup + freshness ────────────────────────────────────

    private static List<NewsClient.NewsArticle> deduplicate(
            List<NewsClient.NewsArticle> articles) {
        var seen = new HashSet<String>();
        var result = new ArrayList<NewsClient.NewsArticle>();
        for (var a : articles) {
            // Dedup by normalized title (first 20 chars, no spaces)
            String key = (a.title() != null ? a.title() : "")
                .replaceAll("\\s+", "").replaceAll("<[^>]+>", "");
            if (key.length() > 20) key = key.substring(0, 20);
            if (seen.add(key)) result.add(a);
        }
        return result;
    }

    private static List<NewsClient.NewsArticle> filterFresh(
            List<NewsClient.NewsArticle> articles, int maxDays) {
        if (maxDays <= 0) return articles; // no filter
        LocalDate cutoff = LocalDate.now().minusDays(maxDays);
        return articles.stream()
            .filter(a -> a.date() == null || !a.date().isBefore(cutoff))
            .collect(Collectors.toList());
    }

    private static String truncate(String s, int maxLen) {
        return s.length() > maxLen ? s.substring(0, maxLen) + "..." : s;
    }
}
