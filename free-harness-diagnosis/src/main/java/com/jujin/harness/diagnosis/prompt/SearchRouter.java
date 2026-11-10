package com.jujin.harness.diagnosis.prompt;
import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.Market;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fetches news for an analyst search via East Money, deduplicates across
 * sources, filters by freshness, and returns ranked results.
 */
public final class SearchRouter {

    private static final Logger LOG = LoggerFactory.getLogger(SearchRouter.class);

    private final NewsClient newsClient;
    @com.jujin.freeway.ioc.annotation.Inject
    public SearchRouter(NewsClient newsClient) {
        this.newsClient = newsClient;
    }

    /**
     * Fetch search results, then filter by freshness (default 7 days) and deduplicate.
     */
    public SearchResult search(String query, String role, Market market, int maxDays) {
        List<NewsClient.NewsArticle> allArticles = new ArrayList<>();
        fetchEastMoney(query, market, allArticles);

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
