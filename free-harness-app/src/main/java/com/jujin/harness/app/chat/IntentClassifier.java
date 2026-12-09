package com.jujin.harness.app.chat;

import java.util.HashMap;
import java.util.List;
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

    // 股票代码模式 — 仅 6 位 A 股代码（2026-11-07 清理：[A-Z]{2,5} 美股残留是
    // "TUI测试" 误路由事故的根源模式，A 股单市场后已无用；诊股另有 \d{6} 白名单）
    private static final Pattern STOCK_CODE_PATTERN = Pattern.compile("\\b[0-9]{6}\\b");

    /**
     * 意图类型 — 只有真路由的四个：诊股/画像引导/荐股进专用 handler，
     * 其余（行情/新闻/搜索/自选/闲聊）统一 CHAT 由 chat agent 工具循环处理
     * （2026-11-07 清理：原 SEARCH_NEWS/SEARCH_STOCK/GET_QUOTE/MANAGE_WATCHLIST
     * 四个意图与 CHAT 路由到同一 handler，是死区分，降为 CHAT 的前置守卫）。
     */
    public enum Intent {
        DIAGNOSIS,              // 诊股
        PROFILE_GUIDANCE,       // 画像引导
        STOCK_RECOMMENDATION,   // 股票推荐
        CHAT,                   // 一般对话（含行情/新闻/搜索/自选——工具循环自主处理）
        CLARIFICATION_NEEDED    // 需要澄清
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
        var stockCodes = extractStockCodes(normalized);
        String stockCode = stockCodes.isEmpty() ? null : stockCodes.get(0);
        if (stockCodes.size() > 1) entities.put("codes", List.copyOf(stockCodes));
        if (stockCode == null) {
            // 尝试解析中文股票名称
            String nameCode = resolveChineseStockName(normalized);
            if (nameCode != null) {
                stockCode = nameCode;
                stockCodes = List.of(nameCode);
                entities.put("nameResolved", true);
            }
        }

        // 1. 画像引导意图
        if (isProfileGuidanceIntent(normalized)) {
            entities.put("input", normalized);
            return new Classification(Intent.PROFILE_GUIDANCE, 0.9, entities);
        }

        // 1.5 批量分析意图 → CHAT（agent 工具循环调用 batch_analyze）
        //     必须早于推荐意图：实测「把自选股批量分析一下，给点建议」含"建议"，
        //     先被 STOCK_RECOMMENDATION 截胡 → 无画像时直接回"未设置投资画像"，
        //     batch_analyze 从未被调用。
        if (BatchIntent.isBatchAnalysis(normalized)) {
            return new Classification(Intent.CHAT, 0.9, entities);
        }

        // 1.6 自选股问法 → CHAT（list_watchlist / watchlist_add / watchlist_remove）
        //     必须早于推荐意图：「帮我把自选股列出来」含"选股"，会被 STOCK_RECOMMENDATION
        //     截胡进画像流程。明确要推荐的说法（"推荐几只自选股"）不在此列。
        if (WatchlistIntent.isWatchlistRequest(normalized)) {
            return new Classification(Intent.CHAT, 0.85, entities);
        }

        // 2. 股票推荐意图（只认明确的“推荐股票/选股”，不接住普通“建议”）
        if (isRecommendationIntent(normalized)) {
            return new Classification(Intent.STOCK_RECOMMENDATION, 0.85, entities);
        }

        // 2.5 数据/回测相关问法 → CHAT（工具循环的 data_status/ensure_data/submit_backtest 处理）
        //     "600036 本地有什么数据""够不够做回测""K线覆盖"——比诊股更具体
        if (normalized.contains("回测") || normalized.contains("backtest")
                || normalized.contains("数据覆盖") || normalized.contains("数据就绪")
                || normalized.contains("本地库") || normalized.contains("够不够")
                || normalized.contains("数据源")) {
            return new Classification(Intent.CHAT, 0.75, entities);
        }

        // 3. 行情/自选/新闻/搜索问法先于诊股 —— 这些问法比"出现股票名"更具体，
        //    统一归 CHAT（chat agent 工具循环里 LLM 自主 lookup_stock→get_quote/
        //    watchlist_add/web 检索）。它们存在的意义是把请求挡在诊断流之外。
        if (isGetQuoteIntent(normalized)) {
            return new Classification(Intent.CHAT, 0.85, entities);
        }
        if (isManageWatchlistIntent(normalized)) {
            return new Classification(Intent.CHAT, 0.8, entities);
        }
        if (isSearchNewsIntent(normalized) || isSearchStockIntent(normalized)) {
            return new Classification(Intent.CHAT, 0.8, entities);
        }

        // 4. 诊股意图 —— 只认明确信号：裸 6 位代码 或 诊股动词。
        //    agent 时代：仅股票名命中不再强推诊断流（名称歧义/工具类请求交给
        //    chat 工具循环——LLM 自主 lookup_stock → get_quote 或向用户澄清）。
        //    实测教训："用 mcp 工具 echo TUI测试" 曾因 TickerResolver 命中 "TUI"
        //    被误路由进诊断流。
        boolean nameResolved = Boolean.TRUE.equals(entities.get("nameResolved"));
        boolean bareCode = stockCode != null && !nameResolved
            && stockCode.matches("\\d{6}");
        boolean explicitDiagnosis = isDiagnosisIntent(normalized);
        // 多标的比较不能塞进单票诊断流——那会把问题、第二个标的和输出要求一起丢掉。
        // 交给 agent 工具循环保留原问，可同时取多家公司数据。
        if (stockCodes.size() > 1 && (bareCode || explicitDiagnosis)) {
            return new Classification(Intent.CHAT, 0.8, entities);
        }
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
        // 裸"风险/设置/期限"会劫持普通讨论（实测："报告里批价和风险分别是什么"被
        // 劫持进画像引导）——必须成词（风险偏好/投资期限等）
        return message.contains("画像") || message.contains("投资风格")
            || message.contains("风险偏好") || message.contains("风险承受")
            || message.contains("投资期限")
            || message.matches("[ABCD]")
            || (message.matches("\\d+") && message.length() != 6);
    }

    /**
     * 是否为推荐意图 — 只认“推荐股票”语义，裸“建议”不得劫持。
     *
     * <p>真机回归（2026-12-09）：用户回答画像问题时说“我才需要你的建议，看是否可以继续补”，
     * 被裸“建议”截胡进荐股路径；该路径只检查结构化画像，于是回“您还没有设置投资画像”，
     * 用户被迫重复“帮我设置投资画像”。投资观点/补仓问题应交给 chat 工具循环。
     */
    private boolean isRecommendationIntent(String message) {
        if (message.contains("选股") || message.contains("买什么")) return true;
        return message.contains("推荐")
            && (message.contains("股票") || message.contains("标的")
                || message.contains("几只") || message.contains("哪些")
                || message.contains("什么"));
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
    /** 提取全部 6 位代码（去重保序），多标的比较不再只留第一个。 */
    private java.util.List<String> extractStockCodes(String message) {
        Matcher matcher = STOCK_CODE_PATTERN.matcher(message);
        var codes = new java.util.LinkedHashSet<String>();
        while (matcher.find()) codes.add(matcher.group(0));
        return java.util.List.copyOf(codes);
    }

    /**
     * 解析中文股票名称 — 直接委托给TickerResolver
     *
     * <p>TickerResolver支持全称匹配和模糊匹配，
     * "茅台" → "贵州茅台" → 600519
     */
    private String resolveChineseStockName(String message) {
        String resolved = com.jujin.harness.market.TickerResolver.resolve(message);
        if (resolved != null) {
            LOG.info("Resolved '{}' → code '{}'", message, resolved);
            return resolved;
        }

        // 精简消息再试：去掉"怎么样"、"如何"、"多少"等常见后缀
        String stripped = message.replaceAll("怎么样|如何|多少|什么|吗|？|\\?|的", "").trim();
        if (!stripped.isEmpty() && !stripped.equals(message)) {
            resolved = com.jujin.harness.market.TickerResolver.resolve(stripped);
            if (resolved != null) {
                LOG.info("Resolved '{}' (stripped from '{}') → code '{}'", stripped, message, resolved);
                return resolved;
            }
        }

        return null;
    }

    /**
     * 提取股票代码（6 位 A 股代码）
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
