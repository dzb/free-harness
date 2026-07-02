package com.jujin.agent.chat;

import com.jujin.agent.analysis.*;
import com.jujin.agent.data.*;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.sse.SseEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.*;

/**
 * Conversational agent — LLM-routed tool calling + multi-turn memory.
 *
 * <p>Receives user messages via SSE stream, routes to appropriate tools
 * (diagnosis, backtest, search, watchlist, etc.), and streams responses
 * back as structured SSE events.
 */
public final class ChatAgent {

    private static final Logger LOG = LoggerFactory.getLogger(ChatAgent.class);
    private static final int MAX_TURNS = 5;

    private final LlmClient deepLlm;
    private final AnalyseGraph diagnoseGraph;
    private final BacktestService backtest;
    private final StockNameIndex stockIdx;
    private final WatchlistStore watchlist;
    private final PortfolioService portfolio;
    private final SearchRouter searchRouter;
    private final ChatMemory memory;

    public ChatAgent(LlmClient deepLlm, AnalyseGraph diagnoseGraph,
                     BacktestService backtest, StockNameIndex stockIdx,
                     WatchlistStore watchlist, PortfolioService portfolio,
                     SearchRouter searchRouter, ChatMemory memory) {
        this.deepLlm = deepLlm;
        this.diagnoseGraph = diagnoseGraph;
        this.backtest = backtest;
        this.stockIdx = stockIdx;
        this.watchlist = watchlist;
        this.portfolio = portfolio;
        this.searchRouter = searchRouter;
        this.memory = memory;
    }

    /**
     * Handle a chat turn. Fallback to chatStructured if tools aren't needed,
     * uses chatWithTools when LLM should actively call tools.
     */
    public void handle(String sessionId, String userMessage, SseEmitter emitter) {
        List<Map<String, Object>> history = memory.load(sessionId);

        // Build context: last few messages as prefix, current question as main
        String context = buildContext(history);
        history.add(Map.of("role", "user", "content", userMessage));

        try {
            // First try with tools — LLM decides if it needs them
            JsonObject resp = deepLlm.chatWithTools(SYSTEM_PROMPT,
                context + "\n\n---\n用户最新问题: " + userMessage,
                ALL_TOOLS, new ToolExecutor(), 3);

            String content = nvs(resp, "reply");
            if (content.isBlank()) content = nvs(resp, "content");
            if (!content.isBlank()) {
                history.add(Map.of("role", "assistant", "content", content));
                memory.save(sessionId, history);
                emitter.send(chatEvent("text", content));
                return;
            }
            if (content != null && !content.isBlank()) {
                history.add(Map.of("role", "assistant", "content", content));
                memory.save(sessionId, history);
                emitter.send(chatEvent("text", content));
                return;
            }
            throw new Exception("Empty LLM response");
        } catch (Exception e) {
            LOG.error("Chat failed for session {}: {}", sessionId, e.getMessage());
            String fallback = "抱歉，处理出错: " + e.getMessage();
            history.add(Map.of("role", "assistant", "content", fallback));
            memory.save(sessionId, history);
            try { emitter.send(chatEvent("text", fallback)); } catch (IOException ignored) {}
        }
    }

    /** Build conversation context from last 5 messages. */
    private static String buildContext(List<Map<String, Object>> history) {
        if (history.isEmpty()) return "";
        var sb = new StringBuilder("--- 对话历史 ---\n");
        int start = Math.max(0, history.size() - 6); // last ~3 exchanges
        for (int i = start; i < history.size(); i++) {
            var m = history.get(i);
            String role = (String) m.getOrDefault("role", "user");
            String content = (String) m.getOrDefault("content", "");
            if (content.length() > 500) content = content.substring(0, 500) + "...";
            sb.append(role).append(": ").append(content).append("\n");
        }
        return sb.toString();
    }

    // ── Tool execution ───────────────────────────────────────

    private class ToolExecutor implements LlmClient.ToolExecutor {
        @Override
        public String execute(String toolName, JsonObject args) {
            try {
                return switch (toolName) {
                    case "runDiagnosis" -> runDiagnosis(args);
                    case "searchNews"   -> searchNews(args);
                    case "searchStock"  -> searchStock(args);
                    case "getQuote"     -> getQuote(args);
                    case "manageWatchlist" -> manageWatchlist(args);
                    case "checkPortfolio"  -> checkPortfolio();
                    default -> "未知工具: " + toolName;
                };
            } catch (Exception e) {
                return "工具执行失败: " + e.getMessage();
            }
        }
    }

    private String runDiagnosis(JsonObject args) {
        String code = nvs(args, "code");
        if (code.isBlank()) return "请提供股票代码";
        String mode = nvs(args, "mode");
        if (mode.isBlank()) mode = "full";
        String phil = nvs(args, "philosophy");
        if (phil.isBlank()) phil = "valueContrarian";

        Market market = Market.detect(code);
        DiagnosisResult r = "light".equals(mode)
            ? diagnoseGraph.diagnoseLight(code, market)
            : diagnoseGraph.diagnose(code, market);
        return r != null ? formatDiagnosis(r) : "诊股失败";
    }

    private String searchNews(JsonObject args) {
        String query = nvs(args, "query");
        if (query.isBlank()) return "请提供搜索关键词";
        var result = searchRouter.search(query, "manager", Market.CN, 7);
        return SearchRouter.format(result);
    }

    private String searchStock(JsonObject args) {
        String query = nvs(args, "query");
        if (query.isBlank()) return "请提供搜索词";
        var results = stockIdx.search(query, 5);
        if (results.isEmpty()) return "未找到匹配的股票";
        var sb = new StringBuilder();
        for (var e : results) {
            sb.append(e.code()).append(" ").append(e.name())
              .append(" (").append(e.market().name()).append(")\n");
        }
        return sb.toString();
    }

    private String getQuote(JsonObject args) {
        String code = nvs(args, "code");
        if (code.isBlank()) return "请提供股票代码";
        // Quick quote via stock index
        var results = stockIdx.search(code, 1);
        if (!results.isEmpty()) {
            var e = results.get(0);
            return e.code() + " " + e.name() + " (" + e.market().name() + ")";
        }
        return "未找到: " + code;
    }

    private String manageWatchlist(JsonObject args) {
        String action = nvs(args, "action");
        String code = nvs(args, "code");
        String marketStr = nvs(args, "market");
        Market m = marketStr.isBlank() ? Market.detect(code) : Market.valueOf(marketStr.toUpperCase());
        var current = watchlist.load(m);

        return switch (action) {
            case "add" -> {
                if (current.contains(code)) yield code + " 已在" + m + "自选中";
                current.add(code);
                watchlist.save(m, current);
                yield "✓ 已添加 " + code + " 到" + m + "自选";
            }
            case "remove" -> {
                current.remove(code);
                watchlist.save(m, current);
                yield "✓ 已从" + m + "自选移除 " + code;
            }
            case "list" -> {
                var sb = new StringBuilder(m + " 自选(" + current.size() + "): ");
                sb.append(String.join(", ", current));
                yield sb.toString();
            }
            default -> "支持: add / remove / list";
        };
    }

    private String checkPortfolio() {
        var state = portfolio.state();
        return "现金: " + (state.cash() != null ? state.cash().toString() : "?")
            + " 持仓数: " + state.holdings().size()
            + " 总市值: " + (state.totalValue() != null ? state.totalValue().toString() : "?")
            + " 盈亏: " + String.format("%+.2f%%", state.pnlPct());
    }

    // ── helpers ──────────────────────────────────────────────

    private static String formatDiagnosis(DiagnosisResult r) {
        var sb = new StringBuilder();
        sb.append("## ").append(r.tickerName()).append(" (").append(r.ticker()).append(") 诊股报告\n\n");
        sb.append("**决策: ").append(r.decision().name())
          .append(" (置信度 ").append(r.confidence()).append("%)**\n\n");
        sb.append(r.reasoning()).append("\n\n");
        sb.append("### 分析师观点\n");
        for (var ar : r.analystReports()) {
            String e = ar.sentiment().equals("bullish") ? "🟢" : ar.sentiment().equals("bearish") ? "🔴" : "🟡";
            String label = AnalystRegistry.ALL.stream()
                .filter(a -> a.role().equals(ar.role())).findFirst()
                .map(AnalystRegistry.Entry::label).orElse(ar.role());
            sb.append(e).append(" **").append(label).append("**: ").append(ar.summary()).append("\n\n");
        }
        return sb.toString();
    }

    static String messagesToPrompt(List<Map<String, Object>> history) {
        var sb = new StringBuilder();
        for (var m : history) {
            String role = (String) m.getOrDefault("role", "user");
            String content = (String) m.getOrDefault("content", "");
            if (content.length() > 2000) content = content.substring(0, 2000) + "...";
            sb.append(role).append(": ").append(content).append("\n\n");
        }
        return sb.toString();
    }

    static String chatEvent(String type, String content) {
        return JsonUtils.stringify(Map.of("type", type, "content", content));
    }

    private static String nvs(JsonObject obj, String key) {
        String v = obj.getString(key);
        return v != null && !v.isBlank() ? v : "";
    }

    @SuppressWarnings("unchecked")
    private static <T> T nv(JsonObject obj, String key, T def) {
        Object v = obj.get(key);
        return v != null ? (T) v : def;
    }

    // ── System prompt ────────────────────────────────────────

    private static final String SYSTEM_PROMPT = """
        You are Freeway Agent, an AI-powered A-share/US/HK stock analysis assistant.
        You help users with stock diagnosis, backtesting, news search, portfolio
        management, and market analysis.

        Available tools:
        - runDiagnosis: analyze a stock with full multi-analyst pipeline.
          Args: {code (required), mode (light/full), philosophy (momentum/valueContrarian/garp/quant)}
        - searchNews: search financial news.
          Args: {query (required)}
        - searchStock: find stock codes by name.
          Args: {query (required)}
        - getQuote: get real-time quote for a stock.
          Args: {code (required)}
        - manageWatchlist: add/remove/list stocks in watchlist.
          Args: {action (add/remove/list), code, market (CN/US/HK)}
        - checkPortfolio: view current portfolio state. No args.

        Guidelines:
        - When user asks about a stock, use runDiagnosis first, then summarize the results.
        - When user mentions a stock by name, use searchStock to find its code.
        - Be concise but thorough. Output in Chinese.
        - Use tools proactively. If unsure, ask the user for clarification.
        - Always respond in Chinese. Be helpful and concise.
        - If you can answer without tools, output JSON: {"reply":"<your answer>"}
        """;

    private static final List<LlmClient.Tool> ALL_TOOLS = List.of(
        new LlmClient.Tool("runDiagnosis", "Run full multi-analyst stock diagnosis. Args: code (required), mode (light/full), philosophy (momentum/valueContrarian/garp/quant)",
            Map.of("type", "object",
                "properties", Map.of(
                    "code", Map.of("type", "string", "description", "Stock code, e.g. 600519"),
                    "mode", Map.of("type", "string", "description", "light or full"),
                    "philosophy", Map.of("type", "string", "description", "momentum/valueContrarian/garp/quant")),
                "required", List.of("code"))),
        new LlmClient.Tool("searchNews", "Search financial news. Args: query (required)",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Search keywords")),
                "required", List.of("query"))),
        new LlmClient.Tool("searchStock", "Find stock codes by name. Args: query (required)",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Stock name or code")),
                "required", List.of("query"))),
        new LlmClient.Tool("getQuote", "Get real-time quote. Args: code (required)",
            Map.of("type", "object",
                "properties", Map.of("code", Map.of("type", "string", "description", "Stock code")),
                "required", List.of("code"))),
        new LlmClient.Tool("manageWatchlist", "Manage watchlist. Args: action (add/remove/list), code, market (CN/US/HK)",
            Map.of("type", "object",
                "properties", Map.of(
                    "action", Map.of("type", "string", "description", "add, remove, or list"),
                    "code", Map.of("type", "string", "description", "Stock code"),
                    "market", Map.of("type", "string", "description", "CN, US, or HK")),
                "required", List.of("action"))),
        new LlmClient.Tool("checkPortfolio", "View current portfolio state. No args.",
            Map.of("type", "object", "properties", Map.of()))
    );
}
