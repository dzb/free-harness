package com.jujin.agent.analysis.analyst;

import com.jujin.agent.analysis.LlmClient.Tool;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.agent.data.SearchRouter;
import com.jujin.freeway.commons.json.JsonObject;

import java.util.List;
import java.util.Map;

/** Shared tool definitions and executors for news-based analysts. */
final class Tools {

    private Tools() {}

    static final List<Tool> SEARCH_NEWS = List.of(
        new Tool("searchNews", "Search financial news. Multi-source (East Money + Xueqiu for retail/industry angle), deduplicated, fresh (7 days).",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Search query in Chinese")),
                "required", List.of("query")))
    );

    /** Execute search with multi-source routing and dedup (preferred). */
    static String execute(String toolName, JsonObject args,
                          SearchRouter router, String role, Market market) {
        if ("searchNews".equals(toolName)) {
            var q = args.getString("query");
            if (q == null) return "Error: query required";
            var result = router.search(q, role, market, 7);
            return SearchRouter.format(result);
        }
        return "Unknown tool: " + toolName;
    }

    /** Fallback: execute with NewsClient only (for analysts without router). */
    static String execute(String toolName, JsonObject args, NewsClient newsClient, Market market) {
        if ("searchNews".equals(toolName)) {
            var q = args.getString("query");
            if (q == null) return "Error: query required";
            var results = newsClient.search(q, market);
            return NewsClient.formatArticles(results);
        }
        return "Unknown tool: " + toolName;
    }
}
