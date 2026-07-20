package com.jujin.agent.chat;

import com.jujin.agent.analysis.AnalyseGraph;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.LocalDataStore;
import com.jujin.agent.data.model.DataSpec;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.model.Freshness;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Enhanced Agent Tools with full implementation.
 */
public class AgentToolsImpl {

    private static final Logger LOG = LoggerFactory.getLogger(AgentToolsImpl.class);

    private final AnalyseGraph analyseGraph;
    private final LocalDataStore dataStore;
    private final WatchlistService watchlistService;

    public AgentToolsImpl(AnalyseGraph analyseGraph,
                          LocalDataStore dataStore,
                          WatchlistService watchlistService) {
        this.analyseGraph = analyseGraph;
        this.dataStore = dataStore;
        this.watchlistService = watchlistService;
    }

    /**
     * Run full diagnosis on a stock.
     */
    @Tool(
        name = "runDiagnosis",
        description = "对指定股票进行AI诊断分析，返回买入/卖出/观望决策和分析报告",
        parameters = {
            @ToolParam(name = "code", description = "股票代码", required = true),
            @ToolParam(name = "market", description = "市场(CN/US/HK)", enumValues = {"CN", "US", "HK"})
        }
    )
    public String runDiagnosis(String code, String market) {
        try {
            Market mkt = market != null ? Market.valueOf(market) : Market.CN;
            var result = analyseGraph.diagnose(code, mkt);

            var json = new LinkedHashMap<String, Object>();
            json.put("code", code);
            json.put("name", result.name() != null ? result.name() : "");
            json.put("decision", result.decision() != null ? result.decision() : "");
            json.put("summary", truncate(result.summary() != null ? result.summary() : "", 300));

            return toJson(json);
        } catch (Exception e) {
            LOG.error("Diagnosis failed for {}", code, e);
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    /**
     * Search for news.
     */
    @Tool(
        name = "searchNews",
        description = "搜索相关新闻，支持关键词搜索",
        parameters = {
            @ToolParam(name = "query", description = "搜索关键词", required = true),
            @ToolParam(name = "limit", description = "返回数量(默认10)", type = "number")
        }
    )
    public String searchNews(String query, Integer limit) {
        try {
            int resultLimit = limit != null ? Math.min(limit, 20) : 10;

            // Use DataStore to fetch news
            var session = dataStore.newSession(query, Market.CN, null);
            var spec = DataSpec.of(DataTopic.NEWS, Freshness.NEWS_CYCLE);
            var newsItems = dataStore.query(session, spec);

            // Filter by keyword
            var filtered = newsItems.stream()
                .filter(item -> {
                    String title = item.raw().get("title");
                    String content = item.raw().get("content");
                    return (title != null && title.contains(query)) ||
                           (content != null && content.contains(query));
                })
                .limit(resultLimit)
                .map(item -> {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("title", item.raw().get("title"));
                    m.put("summary", truncate(item.raw().get("content"), 100));
                    m.put("date", item.raw().get("date"));
                    return m;
                })
                .collect(Collectors.toList());

            var result = new LinkedHashMap<String, Object>();
            result.put("query", query);
            result.put("count", filtered.size());
            result.put("news", filtered);

            return toJson(result);
        } catch (Exception e) {
            LOG.error("News search failed for query: {}", query, e);
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    /**
     * Search for stocks by name or code.
     */
    @Tool(
        name = "searchStock",
        description = "根据股票名称或代码搜索股票",
        parameters = {
            @ToolParam(name = "keyword", description = "搜索关键词(名称或代码)", required = true)
        }
    )
    public String searchStock(String keyword) {
        try {
            // Simple implementation: check if keyword is a code pattern
            var results = new ArrayList<Map<String, Object>>();

            // CN stock pattern: 6 digits
            if (keyword.matches("\\d{6}")) {
                var m = new LinkedHashMap<String, Object>();
                m.put("code", keyword);
                m.put("name", "查询中...");
                m.put("market", "CN");
                results.add(m);
            }
            // US stock pattern: letters
            else if (keyword.matches("[A-Z]+")) {
                var m = new LinkedHashMap<String, Object>();
                m.put("code", keyword);
                m.put("name", "查询中...");
                m.put("market", "US");
                results.add(m);
            }
            // HK stock pattern: 5 digits
            else if (keyword.matches("\\d{5}")) {
                var m = new LinkedHashMap<String, Object>();
                m.put("code", keyword);
                m.put("name", "查询中...");
                m.put("market", "HK");
                results.add(m);
            }
            // Name search (fuzzy match - simplified)
            else {
                // TODO: Implement actual name search
                var m = new LinkedHashMap<String, Object>();
                m.put("message", "名称搜索功能开发中，请使用股票代码");
                results.add(m);
            }

            var result = new LinkedHashMap<String, Object>();
            result.put("keyword", keyword);
            result.put("results", results);

            return toJson(result);
        } catch (Exception e) {
            LOG.error("Stock search failed for keyword: {}", keyword, e);
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    /**
     * Get real-time quote for a stock.
     */
    @Tool(
        name = "getQuote",
        description = "获取股票实时行情(价格/涨跌幅/成交量等)",
        parameters = {
            @ToolParam(name = "code", description = "股票代码", required = true),
            @ToolParam(name = "market", description = "市场(CN/US/HK)", enumValues = {"CN", "US", "HK"})
        }
    )
    public String getQuote(String code, String market) {
        try {
            Market mkt = market != null ? Market.valueOf(market) : Market.CN;

            var session = dataStore.newSession(code, mkt, null);
            var spec = DataSpec.of(DataTopic.QUOTE, Freshness.REALTIME);
            var quotes = dataStore.query(session, spec);

            if (quotes.isEmpty()) {
                return "{\"error\":\"未找到行情数据\"}";
            }

            var quote = quotes.get(0).raw();
            var result = new LinkedHashMap<String, Object>();
            result.put("code", code);
            result.put("name", quote.get("name"));
            result.put("price", quote.get("price"));
            result.put("change", quote.get("change"));
            result.put("changePercent", quote.get("pct_chg"));
            result.put("volume", quote.get("volume"));
            result.put("turnover", quote.get("amount"));

            return toJson(result);
        } catch (Exception e) {
            LOG.error("Quote fetch failed for {}", code, e);
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    /**
     * Manage watchlist (add/remove/list).
     */
    @Tool(
        name = "manageWatchlist",
        description = "管理自选股(添加/删除/查看列表)",
        parameters = {
            @ToolParam(
                name = "action",
                description = "操作类型",
                enumValues = {"add", "remove", "list"},
                required = true
            ),
            @ToolParam(name = "code", description = "股票代码(add/remove时需要)"),
            @ToolParam(name = "market", description = "市场(CN/US/HK)", enumValues = {"CN", "US", "HK"})
        }
    )
    public String manageWatchlist(String action, String code, String market) {
        try {
            return switch (action) {
                case "add" -> {
                    if (code == null) {
                        yield "{\"error\":\"添加自选股需要提供股票代码\"}";
                    }
                    Market mkt = market != null ? Market.valueOf(market) : Market.CN;
                    watchlistService.add(code, mkt);
                    yield "{\"message\":\"已将 " + code + " 加入自选股\"}";
                }
                case "remove" -> {
                    if (code == null) {
                        yield "{\"error\":\"删除自选股需要提供股票代码\"}";
                    }
                    watchlistService.remove(code);
                    yield "{\"message\":\"已将 " + code + " 从自选股移除\"}";
                }
                case "list" -> {
                    var watchlist = watchlistService.list();
                    var result = new LinkedHashMap<String, Object>();
                    result.put("count", watchlist.size());
                    result.put("stocks", watchlist);
                    yield toJson(result);
                }
                default -> "{\"error\":\"未知操作: " + action + "\"}";
            };
        } catch (Exception e) {
            LOG.error("Watchlist operation failed: action={}, code={}", action, code, e);
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    // Helper methods

    private String truncate(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength) + "...";
    }

    private String toJson(Map<String, Object> map) {
        // Simple JSON serialization (would use proper library in production)
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsString(map);
        } catch (Exception e) {
            LOG.error("JSON serialization failed", e);
            return "{}";
        }
    }

    /**
     * Watchlist service placeholder.
     */
    public interface WatchlistService {
        void add(String code, Market market);
        void remove(String code);
        List<Map<String, Object>> list();
    }
}
