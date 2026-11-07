package com.jujin.harness.chat;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 意图识别器 - 基于规则的分类
 *
 * <p>识别用户消息的意图并提取实体。
 */
public final class IntentClassifier {

    private static final Logger LOG = LoggerFactory.getLogger(IntentClassifier.class);

    // 股票代码模式
    private static final Pattern STOCK_CODE_PATTERN = Pattern.compile(
        "\\b([0-9]{6}|[A-Z]{2,5})\\b"
    );

    /**
     * 意图类型
     */
    public enum Intent {
        DIAGNOSIS,              // 诊股
        PROFILE_GUIDANCE,       // 画像引导
        STOCK_RECOMMENDATION,   // 股票推荐
        SEARCH_NEWS,           // 搜索新闻
        SEARCH_STOCK,          // 搜索股票
        GET_QUOTE,             // 查询行情
        MANAGE_WATCHLIST,      // 管理自选
        CHAT,                  // 一般对话
        CLARIFICATION_NEEDED   // 需要澄清
    }

    /**
     * 分类用户消息
     */
    public Classification classify(String message) {
        if (message == null || message.isBlank()) {
            return Classification.clarificationNeeded();
        }

        String normalized = message.trim();
        Map<String, Object> entities = new HashMap<>();

        // 0. 提取股票名称或代码（统一入口）
        String stockCode = extractStockCode(normalized);
        if (stockCode == null) {
            // 尝试解析中文股票名称
            String nameCode = resolveChineseStockName(normalized);
            if (nameCode != null) {
                stockCode = nameCode;
                entities.put("nameResolved", true);
            }
        }

        // 1. 画像引导意图
        if (isProfileGuidanceIntent(normalized)) {
            entities.put("input", normalized);
            return new Classification(Intent.PROFILE_GUIDANCE, 0.9, entities);
        }

        // 2. 股票推荐意图
        if (isRecommendationIntent(normalized)) {
            return new Classification(Intent.STOCK_RECOMMENDATION, 0.85, entities);
        }

        // 2.5 数据/回测相关问法 → CHAT（工具循环的 resolve_data/submit_backtest 处理）
        //     "600036 本地有什么数据""够不够做回测""K线覆盖"——比诊股更具体
        if (normalized.contains("回测") || normalized.contains("backtest")
                || normalized.contains("数据覆盖") || normalized.contains("数据就绪")
                || normalized.contains("本地库") || normalized.contains("够不够")
                || normalized.contains("数据源")) {
            return new Classification(Intent.CHAT, 0.75, entities);
        }

        // 3. 行情/自选/搜索新闻意图先于诊股 —— 这些问法比"出现股票名"更具体，
        //    且由 chat 工具循环处理（LLM 自主 search_stock→get_quote/watchlist_add）
        if (isGetQuoteIntent(normalized)) {
            entities.put("code", stockCode != null ? stockCode : "");
            return new Classification(Intent.GET_QUOTE, 0.85, entities);
        }
        if (isManageWatchlistIntent(normalized)) {
            entities.put("action", extractWatchlistAction(normalized));
            if (stockCode != null) entities.put("code", stockCode);
            return new Classification(Intent.MANAGE_WATCHLIST, 0.8, entities);
        }
        if (isSearchNewsIntent(normalized)) {
            String keyword = extractKeyword(normalized, "新闻|消息|资讯");
            if (keyword != null) {
                entities.put("keyword", keyword);
                return new Classification(Intent.SEARCH_NEWS, 0.8, entities);
            }
            return new Classification(Intent.CHAT, 0.6, entities);
        }
        if (isSearchStockIntent(normalized)) {
            String keyword = extractKeyword(normalized, "搜索|查找|找");
            if (keyword != null) {
                entities.put("keyword", keyword);
                return new Classification(Intent.SEARCH_STOCK, 0.8, entities);
            }
            return new Classification(Intent.CHAT, 0.6, entities);
        }

        // 4. 诊股意图 —— 只认明确信号：裸 6 位代码 或 诊股动词。
        //    agent 时代：仅股票名命中不再强推诊断流（名称歧义/工具类请求交给
        //    chat 工具循环——LLM 自主 search_stock → get_quote 或向用户澄清）。
        //    实测教训："用 mcp 工具 echo TUI测试" 曾因 TickerResolver 命中 "TUI"
        //    被误路由进诊断流。
        boolean nameResolved = Boolean.TRUE.equals(entities.get("nameResolved"));
        boolean bareCode = stockCode != null && !nameResolved
            && stockCode.matches("\\d{6}");
        boolean explicitDiagnosis = isDiagnosisIntent(normalized);
        if (bareCode || explicitDiagnosis) {
            if (stockCode != null) {
                entities.put("code", stockCode);
                return new Classification(Intent.DIAGNOSIS, 0.9, entities);
            } else {
                // 有诊股关键词但没有代码/名称
                return Classification.clarificationNeeded();
            }
        }
        if (stockCode != null) {
            // 名称命中但无诊股动词 → 对话（工具循环自主处理）
            return new Classification(Intent.CHAT, 0.7, entities);
        }

        // 5. 一般对话
        return new Classification(Intent.CHAT, 0.5, entities);
    }

    /**
     * 是否为画像引导意图
     */
    private boolean isProfileGuidanceIntent(String message) {
        // 画像问答的单字母/小数字回答；裸 6 位代码是股票不是画像回答（2026-11-07 修复）
        return message.contains("画像") || message.contains("设置")
            || message.contains("投资风格") || message.contains("风险")
            || message.contains("期限")
            || message.matches("[ABCD]")
            || (message.matches("\\d+") && message.length() != 6);
    }

    /**
     * 是否为推荐意图
     */
    private boolean isRecommendationIntent(String message) {
        return message.contains("推荐") || message.contains("选股")
            || message.contains("买什么") || message.contains("建议");
    }

    /**
     * 是否为诊股意图
     */
    private boolean isDiagnosisIntent(String message) {
        return message.contains("诊") || message.contains("分析")
            || message.contains("怎么样") || message.contains("如何")
            || message.contains("看法");
    }

    /**
     * 是否为搜索新闻意图
     */
    private boolean isSearchNewsIntent(String message) {
        return message.contains("新闻") || message.contains("消息")
            || message.contains("资讯");
    }

    /**
     * 是否为搜索股票意图
     */
    private boolean isSearchStockIntent(String message) {
        return (message.contains("搜索") || message.contains("查找") || message.contains("找"))
            && !message.contains("新闻");
    }

    /**
     * 是否为查询行情意图
     */
    private boolean isGetQuoteIntent(String message) {
        return message.contains("行情") || message.contains("价格")
            || message.contains("多少钱") || message.contains("报价")
            || message.contains("均线") || message.contains("macd") || message.contains("MACD")
            || message.contains("rsi") || message.contains("RSI") || message.contains("kdj")
            || message.contains("KDJ") || message.contains("boll") || message.contains("BOLL")
            || message.contains("指标") || message.contains("金叉") || message.contains("死叉")
            || message.contains("K线") || message.contains("k线") || message.contains("成交量");
    }

    /**
     * 是否为管理自选意图
     */
    private boolean isManageWatchlistIntent(String message) {
        return message.contains("自选") || message.contains("加入")
            || message.contains("删除") || message.contains("移除");
    }

    /**
     * 提取股票代码（6位数字或美股代码）
     */
    private String extractStockCode(String message) {
        Matcher matcher = STOCK_CODE_PATTERN.matcher(message);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return null;
    }

    /**
     * 解析中文股票名称 — 直接委托给TickerResolver
     *
     * <p>TickerResolver支持全称匹配和模糊匹配，
     * "茅台" → "贵州茅台" → 600519
     */
    private String resolveChineseStockName(String message) {
        String resolved = com.jujin.harness.data.TickerResolver.resolve(message);
        if (resolved != null) {
            LOG.info("Resolved '{}' → code '{}'", message, resolved);
            return resolved;
        }

        // 精简消息再试：去掉"怎么样"、"如何"、"多少"等常见后缀
        String stripped = message.replaceAll("怎么样|如何|多少|什么|吗|？|\\?|的", "").trim();
        if (!stripped.isEmpty() && !stripped.equals(message)) {
            resolved = com.jujin.harness.data.TickerResolver.resolve(stripped);
            if (resolved != null) {
                LOG.info("Resolved '{}' (stripped from '{}') → code '{}'", stripped, message, resolved);
                return resolved;
            }
        }

        return null;
    }

    /**
     * 提取关键词
     */
    private String extractKeyword(String message, String removePattern) {
        String keyword = message.replaceAll(removePattern, "").trim();
        return keyword.isBlank() ? null : keyword;
    }

    /**
     * 提取自选操作
     */
    private String extractWatchlistAction(String message) {
        if (message.contains("加入") || message.contains("添加")) {
            return "add";
        } else if (message.contains("删除") || message.contains("移除")) {
            return "remove";
        } else {
            return "list";
        }
    }

    /**
     * 分类结果
     */
    public record Classification(
        Intent intent,
        double confidence,
        Map<String, Object> entities
    ) {
        public boolean needsClarification() {
            return intent == Intent.CLARIFICATION_NEEDED || confidence < 0.6;
        }

        public static Classification clarificationNeeded() {
            return new Classification(Intent.CLARIFICATION_NEEDED, 0.0, Map.of());
        }
    }
}
