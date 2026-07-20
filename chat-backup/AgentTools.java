package com.jujin.agent.chat;

import com.jujin.agent.analysis.AnalyseGraph;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Standard tools available to the chat agent.
 *
 * <p>Tools are registered via annotations and can be invoked by the LLM
 * during conversation.
 */
public class AgentTools {

    private final AnalyseGraph analyseGraph;

    public AgentTools(AnalyseGraph analyseGraph) {
        this.analyseGraph = analyseGraph;
    }

    /**
     * Run full diagnosis on a stock.
     */
    @Tool(
        name = "runDiagnosis",
        description = "对指定股票进行AI诊断分析，返回买入/卖出/观望决策和分析报告",
        parameters = {
            @ToolParam(
                name = "code",
                description = "股票代码，例如: 600519(A股) / AAPL(美股) / 00700(港股)",
                required = true
            ),
            @ToolParam(
                name = "market",
                description = "市场代码",
                type = "string",
                enumValues = {"CN", "US", "HK"},
                required = false
            )
        }
    )
    public String runDiagnosis(String code, String market) {
        try {
            // Default to CN if not specified
            Market mkt = market != null ? Market.valueOf(market.toUpperCase()) : Market.CN;

            // Run diagnosis
            var result = analyseGraph.diagnose(code, mkt);

            // Format result for LLM
            var formatted = new LinkedHashMap<String, Object>();
            formatted.put("code", result.code());
            formatted.put("name", result.name());
            formatted.put("decision", result.decision());
            formatted.put("summary", result.summary());

            if (result.analystReports() != null && !result.analystReports().isEmpty()) {
                var reports = result.analystReports().stream()
                    .limit(3) // Top 3 reports only to save context
                    .map(r -> Map.of("name", r.name(), "content", truncate(r.content(), 200)))
                    .toList();
                formatted.put("topReports", reports);
            }

            if (result.risk() != null) {
                formatted.put("risk", truncate(result.risk(), 150));
            }

            return JsonUtils.stringify(formatted);

        } catch (Exception e) {
            return "{\"error\": \"诊断失败: " + e.getMessage() + "\"}";
        }
    }

    /**
     * Search for stocks by name or code.
     */
    @Tool(
        name = "searchStock",
        description = "根据股票名称或代码搜索股票",
        parameters = {
            @ToolParam(
                name = "keyword",
                description = "搜索关键词，例如: 茅台 / 600519 / 腾讯",
                required = true
            )
        }
    )
    public String searchStock(String keyword) {
        // TODO: Implement stock search
        return "{\"message\": \"股票搜索功能开发中\"}";
    }

    /**
     * Search for news.
     */
    @Tool(
        name = "searchNews",
        description = "搜索相关新闻",
        parameters = {
            @ToolParam(
                name = "query",
                description = "搜索关键词",
                required = true
            ),
            @ToolParam(
                name = "limit",
                description = "返回结果数量",
                type = "number",
                required = false
            )
        }
    )
    public String searchNews(String query, Integer limit) {
        // TODO: Implement news search
        return "{\"message\": \"新闻搜索功能开发中\"}";
    }

    /**
     * Get real-time quote for a stock.
     */
    @Tool(
        name = "getQuote",
        description = "获取股票实时行情",
        parameters = {
            @ToolParam(name = "code", description = "股票代码", required = true),
            @ToolParam(name = "market", description = "市场代码", enumValues = {"CN", "US", "HK"}, required = false)
        }
    )
    public String getQuote(String code, String market) {
        // TODO: Implement quote retrieval
        return "{\"message\": \"行情查询功能开发中\"}";
    }

    /**
     * Manage watchlist (add/remove/list).
     */
    @Tool(
        name = "manageWatchlist",
        description = "管理自选股(添加/删除/列表)",
        parameters = {
            @ToolParam(
                name = "action",
                description = "操作类型",
                enumValues = {"add", "remove", "list"},
                required = true
            ),
            @ToolParam(name = "code", description = "股票代码(add/remove时需要)", required = false),
            @ToolParam(name = "market", description = "市场代码", required = false)
        }
    )
    public String manageWatchlist(String action, String code, String market) {
        // TODO: Implement watchlist management
        return "{\"message\": \"自选股管理功能开发中\"}";
    }

    // Helper methods

    private String truncate(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength) + "...";
    }
}
