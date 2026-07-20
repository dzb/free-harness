package com.jujin.agent.chat;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Intent classifier - determines user intent from message.
 *
 * <p>Classifies messages into categories:
 * <ul>
 *   <li>DIAGNOSIS - 诊股需求</li>
 *   <li>SEARCH_NEWS - 搜索新闻</li>
 *   <li>SEARCH_STOCK - 搜索股票</li>
 *   <li>GET_QUOTE - 查询行情</li>
 *   <li>MANAGE_WATCHLIST - 管理自选股</li>
 *   <li>CHAT - 一般对话</li>
 *   <li>CLARIFICATION_NEEDED - 需要澄清</li>
 * </ul>
 */
public class IntentClassifier {

    /**
     * User intent categories.
     */
    public enum Intent {
        DIAGNOSIS,          // 诊股分析
        SEARCH_NEWS,        // 搜索新闻
        SEARCH_STOCK,       // 搜索股票
        GET_QUOTE,          // 查询行情
        MANAGE_WATCHLIST,   // 管理自选股
        CHAT,               // 闲聊/一般对话
        CLARIFICATION_NEEDED // 需要澄清
    }

    /**
     * Classification result.
     */
    public record Classification(
        Intent intent,
        double confidence,
        Map<String, Object> entities
    ) {
        public boolean needsClarification() {
            return intent == Intent.CLARIFICATION_NEEDED || confidence < 0.6;
        }
    }

    /**
     * Classify user message.
     */
    public static Classification classify(String message) {
        if (message == null || message.isBlank()) {
            return new Classification(Intent.CLARIFICATION_NEEDED, 0.0, Map.of());
        }

        message = message.toLowerCase().trim();

        // Extract entities
        var entities = new HashMap<String, Object>();
        var stockCodes = PronounResolver.extractStockCodes(message);
        if (!stockCodes.isEmpty()) {
            entities.put("stocks", stockCodes);
        }

        // Rule-based classification (simple but effective)

        // 1. Diagnosis intent
        if (matchesDiagnosis(message)) {
            double confidence = stockCodes.isEmpty() ? 0.5 : 0.9;
            return new Classification(Intent.DIAGNOSIS, confidence, entities);
        }

        // 2. Search news intent
        if (matchesSearchNews(message)) {
            return new Classification(Intent.SEARCH_NEWS, 0.85, entities);
        }

        // 3. Search stock intent
        if (matchesSearchStock(message)) {
            return new Classification(Intent.SEARCH_STOCK, 0.85, entities);
        }

        // 4. Get quote intent
        if (matchesGetQuote(message)) {
            double confidence = stockCodes.isEmpty() ? 0.5 : 0.9;
            return new Classification(Intent.GET_QUOTE, confidence, entities);
        }

        // 5. Watchlist intent
        if (matchesWatchlist(message)) {
            double confidence = stockCodes.isEmpty() && !message.contains("列表") ? 0.5 : 0.9;
            return new Classification(Intent.MANAGE_WATCHLIST, confidence, entities);
        }

        // 6. General chat
        return new Classification(Intent.CHAT, 0.7, entities);
    }

    // Pattern matchers

    private static boolean matchesDiagnosis(String msg) {
        return contains(msg,
            "怎么看", "怎么样", "如何", "分析", "诊断", "评估",
            "买入", "卖出", "观望", "建议", "推荐"
        );
    }

    private static boolean matchesSearchNews(String msg) {
        return contains(msg,
            "搜索.*新闻", "查找.*新闻", "找.*新闻", "新闻.*搜索",
            "有什么新闻", "最近.*新闻", "相关新闻"
        );
    }

    private static boolean matchesSearchStock(String msg) {
        return contains(msg,
            "搜索.*股票", "查找.*股票", "找.*股票",
            "搜.*公司", "查.*公司"
        ) && !msg.contains("新闻");
    }

    private static boolean matchesGetQuote(String msg) {
        return contains(msg,
            "价格", "行情", "多少钱", "涨跌", "涨幅", "跌幅",
            "成交量", "换手率", "实时", "当前"
        ) && !contains(msg, "分析", "诊断", "建议");
    }

    private static boolean matchesWatchlist(String msg) {
        return contains(msg,
            "加入自选", "添加.*自选", "自选.*加",
            "删除.*自选", "移除.*自选", "自选.*删",
            "自选股", "我的自选", "自选列表"
        );
    }

    private static boolean contains(String msg, String... patterns) {
        for (String pattern : patterns) {
            if (Pattern.compile(pattern).matcher(msg).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Generate clarification prompt based on intent and missing info.
     */
    public static String generateClarification(Classification classification) {
        var entities = classification.entities();

        return switch (classification.intent()) {
            case DIAGNOSIS -> {
                if (!entities.containsKey("stocks")) {
                    yield "好的，请问您想分析哪只股票？请提供股票代码或名称。";
                }
                yield null;
            }
            case SEARCH_NEWS -> {
                if (!entities.containsKey("query") &&
                    (!entities.containsKey("stocks") ||
                     ((List<?>) entities.get("stocks")).isEmpty())) {
                    yield "好的，请问您想搜索什么关键词的新闻？";
                }
                yield null;
            }
            case GET_QUOTE -> {
                if (!entities.containsKey("stocks")) {
                    yield "好的，请问您想查询哪只股票的行情？";
                }
                yield null;
            }
            case MANAGE_WATCHLIST -> {
                if (!entities.containsKey("stocks") && !hasAction(entities, "list")) {
                    yield "好的，请问您想操作哪只股票？";
                }
                yield null;
            }
            case CLARIFICATION_NEEDED -> "抱歉，我没有理解您的意思。您可以：\n" +
                "• 诊股：「茅台怎么看」\n" +
                "• 搜索新闻：「搜索白酒相关新闻」\n" +
                "• 查询行情：「茅台现在多少钱」\n" +
                "• 管理自选：「把茅台加入自选」";
            default -> null;
        };
    }

    private static boolean hasAction(Map<String, Object> entities, String action) {
        var actions = (List<?>) entities.get("actions");
        return actions != null && actions.contains(action);
    }
}
