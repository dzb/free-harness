package com.jujin.agent.analysis.analyst;

import com.jujin.agent.analysis.LlmClient.Tool;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.freeway.commons.json.JsonObject;

import java.util.List;
import java.util.Map;
import java.util.List;
import java.util.Map;

/** Shared tool definitions and executors for news-based analysts. */
final class Tools {

    private Tools() {}

    static final List<Tool> SEARCH_NEWS = List.of(
        new Tool("searchNews", "Search supplementary financial news.",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Search query in Chinese")),
                "required", List.of("query")))
    );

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
