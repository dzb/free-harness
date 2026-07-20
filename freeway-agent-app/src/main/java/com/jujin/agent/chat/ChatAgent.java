package com.jujin.agent.chat;

import com.jujin.agent.analyst.AnalyseGraph;
import com.jujin.agent.analyst.DiagnosisResult;
import com.jujin.agent.analyst.DiagnosisStoreV2;
import com.jujin.agent.data.Market;
import com.jujin.agent.profile.InvestorProfile;
import com.jujin.agent.profile.ProfileGuidanceAgent;
import com.jujin.agent.profile.UserProfileStore;
import com.jujin.agent.profile.StyleBasedStockPicker;
import com.jujin.agent.profile.StyleMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Optional;
import java.util.List;
import java.util.Map;

/**
 * ChatAgent v2 - 对话式Agent（重建版）
 *
 * <p>架构升级：
 * <ul>
 *   <li>集成IntentClassifier（Phase 3）
 *   <li>路由到专用Agent：诊股、画像、推荐
 *   <li>对话历史管理
 *   <li>多轮对话上下文
 * </ul>
 */
public final class ChatAgent {

    private static final Logger LOG = LoggerFactory.getLogger(ChatAgent.class);

    private final IntentClassifier intentClassifier;
    private final AnalyseGraph analyseGraph;
    private final ProfileGuidanceAgent profileGuidanceAgent;
    private final StyleBasedStockPicker stockPicker;
    private final StyleMatcher styleMatcher;
    private final UserProfileStore profileStore;
    private final ChatMemory chatMemory;
    private final DiagnosisStoreV2 diagnosisStore;

    @com.jujin.freeway.ioc.annotation.Inject
    public ChatAgent(
        IntentClassifier intentClassifier,
        AnalyseGraph analyseGraph,
        ProfileGuidanceAgent profileGuidanceAgent,
        StyleBasedStockPicker stockPicker,
        StyleMatcher styleMatcher,
        UserProfileStore profileStore,
        ChatMemory chatMemory,
        DiagnosisStoreV2 diagnosisStore
    ) {
        this.intentClassifier = intentClassifier;
        this.analyseGraph = analyseGraph;
        this.profileGuidanceAgent = profileGuidanceAgent;
        this.stockPicker = stockPicker;
        this.styleMatcher = styleMatcher;
        this.profileStore = profileStore;
        this.chatMemory = chatMemory;
        this.diagnosisStore = diagnosisStore;
    }

    /**
     * 处理用户消息
     *
     * @param userId 用户ID
     * @param userMessage 用户消息
     * @return 回复消息
     */
    public ChatResponse chat(String userId, String userMessage) {
        String sessionId = chatMemory.getOrCreateSession(userId);

        LOG.info("Chat request from user {}, session {}: {}", userId, sessionId, userMessage);

        // 保存用户消息到历史
        chatMemory.addMessage(sessionId, ChatMessage.user(userMessage));

        try {
            // 1. 意图识别
            IntentClassifier.Classification classification = intentClassifier.classify(userMessage);

            LOG.debug("Intent classified: {} (confidence: {})",
                classification.intent(), classification.confidence());

            // 2. 检查是否需要澄清
            if (classification.needsClarification()) {
                String clarification = generateClarification(classification);
                chatMemory.addMessage(sessionId, ChatMessage.assistant(clarification));
                return ChatResponse.text(clarification);
            }

            // 3. 路由到相应处理器
            ChatResponse response = routeIntent(userId, sessionId, classification);

            // 4. 保存助手回复到历史
            if (response.text() != null) {
                chatMemory.addMessage(sessionId, ChatMessage.assistant(response.text()));
            }

            return response;

        } catch (Exception e) {
            LOG.error("Error processing chat message: {}", e.getMessage(), e);
            String errorMsg = "抱歉，处理您的消息时出现错误：" + e.getMessage();
            chatMemory.addMessage(sessionId, ChatMessage.assistant(errorMsg));
            return ChatResponse.error(errorMsg);
        }
    }

    /**
     * 根据意图路由到相应处理器
     */
    private ChatResponse routeIntent(String userId, String sessionId, IntentClassifier.Classification classification) {
        return switch (classification.intent()) {
            case DIAGNOSIS -> handleDiagnosis(classification);
            case PROFILE_GUIDANCE -> handleProfileGuidance(userId, classification);
            case STOCK_RECOMMENDATION -> handleRecommendation(userId);
            case SEARCH_NEWS -> handleSearchNews(classification);
            case SEARCH_STOCK -> handleSearchStock(classification);
            case GET_QUOTE -> handleGetQuote(classification);
            case MANAGE_WATCHLIST -> handleManageWatchlist(classification);
            case CHAT -> handleGeneralChat(userMessage(sessionId));
            default -> ChatResponse.text("抱歉，我还不太理解您的意思。您可以：\n" +
                "1. 诊股：输入股票代码或名称\n" +
                "2. 画像引导：说\"帮我设置投资画像\"\n" +
                "3. 获取推荐：说\"推荐股票\"");
        };
    }

    /**
     * 处理诊股请求 — 当日已诊断则直接返回结果，否则返回轻量流式诊断（light + trend）
     */
    private ChatResponse handleDiagnosis(IntentClassifier.Classification classification) {
        String code = (String) classification.entities().get("code");
        if (code == null || code.isBlank()) {
            return ChatResponse.text("请问您想诊断哪只股票？请提供股票代码或名称。");
        }

        Market market = determineMarket(code);

        // 检查当日是否已诊断 — 有则直接返回
        Optional<Map<String, Object>> existing = diagnosisStore.loadLatest(code, market, "trend");
        if (existing.isPresent()) {
            Map<String, Object> diag = existing.get();
            String report = formatDiagnosisResultFromMap(code, diag);
            LOG.info("Returning existing diagnosis for {}", code);
            return ChatResponse.text("📊 " + code + " 的当日诊断结果：\n\n" + report);
        }

        LOG.info("Streaming new diagnosis for {} ({})", code, market);

        // 对话诊股默认 light 模式 + 趋势风格，不等 full 模式的 5 分钟
        String streamUrl = String.format("/api/analysis/%s/stream?mode=light&investStyle=momentum", code);
        return ChatResponse.diagnosisStreaming(
            "正在诊断 " + code + "，请稍候...",
            code,
            market,
            streamUrl
        );
    }

    /**
     * 从已有诊断记录格式化显示文本
     */
    private String formatDiagnosisResultFromMap(String code, Map<String, Object> diag) {
        StringBuilder sb = new StringBuilder();
        sb.append("股票：").append(diag.get("name")).append(" (").append(code).append(")\n");
        sb.append("诊断日期：").append(diag.get("date")).append("\n");
        sb.append("决策：").append(diag.get("decision")).append("\n");
        sb.append("置信度：").append(diag.get("confidence")).append("%").append("\n");
        if (diag.get("position") != null && ((Number) diag.get("position")).intValue() > 0) {
            sb.append("建议仓位：").append(diag.get("position")).append("%\n");
        }
        if (diag.get("reasoning") != null) {
            String reasoning = (String) diag.get("reasoning");
            sb.append("\n诊断摘要：").append(reasoning.length() > 200 ? reasoning.substring(0, 200) + "..." : reasoning).append("\n");
        }
        sb.append("\n💡 如需重新诊断请回复：重新诊断 ").append(code);
        return sb.toString();
    }

    /**
     * 处理画像引导
     */
    private ChatResponse handleProfileGuidance(String userId, IntentClassifier.Classification classification) {
        String input = (String) classification.entities().get("input");

        // 如果是首次引导，调用start
        if (input == null || input.isBlank() || input.contains("设置") || input.contains("开始")) {
            ProfileGuidanceAgent.GuidanceResponse guidanceResp = profileGuidanceAgent.startGuidance(userId);
            return ChatResponse.profileGuidance(guidanceResp);
        }

        // 否则作为回答处理
        ProfileGuidanceAgent.GuidanceResponse guidanceResp = profileGuidanceAgent.handleAnswer(userId, input);
        return ChatResponse.profileGuidance(guidanceResp);
    }

    /**
     * 处理股票推荐
     */
    private ChatResponse handleRecommendation(String userId) {
        // 检查是否有画像
        var profileOpt = profileStore.load(userId);
        if (profileOpt.isEmpty()) {
            return ChatResponse.text(
                "您还没有设置投资画像。我可以帮您设置，这样能给您更个性化的推荐。\n" +
                "请说\"帮我设置投资画像\"开始。"
            );
        }

        InvestorProfile profile = profileOpt.get();

        try {
            var recommendations = stockPicker.recommend(profile, Market.CN, 5);

            if (recommendations.isEmpty()) {
                return ChatResponse.text("抱歉，暂时没有找到合适的推荐股票。");
            }

            String response = formatRecommendations(profile, recommendations);
            return ChatResponse.recommendations(response, recommendations);

        } catch (Exception e) {
            LOG.error("Recommendation failed: {}", e.getMessage(), e);
            return ChatResponse.text("获取推荐时出错：" + e.getMessage());
        }
    }

    /**
     * 处理搜索新闻
     */
    private ChatResponse handleSearchNews(IntentClassifier.Classification classification) {
        String keyword = (String) classification.entities().get("keyword");
        if (keyword == null || keyword.isBlank()) {
            return ChatResponse.text("请问您想搜索什么关键词的新闻？");
        }

        // TODO: 实现新闻搜索
        return ChatResponse.text("新闻搜索功能即将推出，敬请期待！");
    }

    /**
     * 处理搜索股票
     */
    private ChatResponse handleSearchStock(IntentClassifier.Classification classification) {
        String keyword = (String) classification.entities().get("keyword");
        if (keyword == null || keyword.isBlank()) {
            return ChatResponse.text("请问您想搜索什么股票？");
        }

        // TODO: 实现股票搜索
        return ChatResponse.text("股票搜索功能即将推出，敬请期待！");
    }

    /**
     * 处理查询行情
     */
    private ChatResponse handleGetQuote(IntentClassifier.Classification classification) {
        String code = (String) classification.entities().get("code");
        if (code == null || code.isBlank()) {
            return ChatResponse.text("请问您想查询哪只股票的行情？");
        }

        // TODO: 实现行情查询
        return ChatResponse.text("行情查询功能即将推出，敬请期待！");
    }

    /**
     * 处理管理自选
     */
    private ChatResponse handleManageWatchlist(IntentClassifier.Classification classification) {
        String action = (String) classification.entities().get("action");
        String code = (String) classification.entities().get("code");

        // TODO: 实现自选管理
        return ChatResponse.text("自选管理功能即将推出，敬请期待！");
    }

    /**
     * 处理一般对话
     */
    private ChatResponse handleGeneralChat(String message) {
        // TODO: 集成LLM进行一般对话
        return ChatResponse.text("您好！我是智能选股助手，可以帮您：\n" +
            "1. 诊断股票 - 输入股票代码\n" +
            "2. 设置画像 - 说\"帮我设置投资画像\"\n" +
            "3. 获取推荐 - 说\"推荐股票\"");
    }

    /**
     * 生成澄清提示
     */
    private String generateClarification(IntentClassifier.Classification classification) {
        // TODO: 基于意图生成更智能的澄清
        return "抱歉，我没有完全理解您的意思。您可以：\n" +
            "- 输入股票代码进行诊断（如：600519）\n" +
            "- 说\"帮我设置投资画像\"进行个性化设置\n" +
            "- 说\"推荐股票\"获取推荐";
    }

    /**
     * 格式化诊断结果
     */
    private String formatDiagnosisResult(String code, DiagnosisResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("【").append(code).append(" 诊断结果】\n\n");
        sb.append("决策：").append(result.decision().name()).append("\n");
        sb.append("置信度：").append(String.format("%.1f%%", result.confidence().doubleValue() * 100)).append("\n\n");

        if (result.analystReports() != null && !result.analystReports().isEmpty()) {
            sb.append("分析师观点：\n");
            for (DiagnosisResult.AnalystReport report : result.analystReports()) {
                sb.append("• ").append(report.role()).append(": ")
                  .append(report.summary()).append("\n");
            }
        }

        return sb.toString();
    }

    /**
     * 格式化推荐结果
     */
    private String formatRecommendations(InvestorProfile profile,
                                        List<StyleBasedStockPicker.StockRecommendation> recommendations) {
        StringBuilder sb = new StringBuilder();
        sb.append("根据您的投资画像（").append(profile.style().label()).append("），")
          .append("为您推荐以下股票：\n\n");

        int rank = 1;
        for (StyleBasedStockPicker.StockRecommendation rec : recommendations) {
            sb.append(rank++).append(". ").append(rec.code()).append(" ").append(rec.name())
              .append(" (评分: ").append(String.format("%.1f", rec.score())).append(")\n")
              .append("   理由: ").append(rec.reason()).append("\n\n");
        }

        return sb.toString();
    }

    /**
     * 获取会话中最后一条用户消息
     */
    private String userMessage(String sessionId) {
        List<ChatMessage> messages = chatMemory.getMessages(sessionId);
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).role() == ChatMessage.Role.USER) {
                return messages.get(i).content();
            }
        }
        return "";
    }

    /**
     * 判断市场
     */
    private Market determineMarket(String code) {
        if (code.startsWith("6") || code.startsWith("0") || code.startsWith("3")) {
            return Market.CN;
        } else if (code.length() <= 5 && code.matches("\\d+")) {
            return Market.HK;
        } else {
            return Market.US;
        }
    }

    /**
     * 对话响应
     */
    public sealed interface ChatResponse {

        String text();

        record TextResponse(String text) implements ChatResponse {}

        record DiagnosisResponse(String text, DiagnosisResult result) implements ChatResponse {}

        record DiagnosisStreamingResponse(
            String text,
            String code,
            Market market,
            String streamUrl
        ) implements ChatResponse {}

        record ProfileGuidanceResponse(
            String text,
            ProfileGuidanceAgent.GuidanceResponse guidance
        ) implements ChatResponse {
            public ProfileGuidanceResponse(ProfileGuidanceAgent.GuidanceResponse guidance) {
                this(formatGuidance(guidance), guidance);
            }

            private static String formatGuidance(ProfileGuidanceAgent.GuidanceResponse g) {
                return switch (g) {
                    case ProfileGuidanceAgent.GuidanceResponse.Question q ->
                        q.question() + "\n" + String.join("\n", q.options());
                    case ProfileGuidanceAgent.GuidanceResponse.InputRequired input ->
                        input.question() + "\n提示：" + input.placeholder();
                    case ProfileGuidanceAgent.GuidanceResponse.Clarification c ->
                        c.message();
                    case ProfileGuidanceAgent.GuidanceResponse.Confirmation c ->
                        "请确认您的投资画像：\n" + formatProfile(c.profile());
                    case ProfileGuidanceAgent.GuidanceResponse.Complete c ->
                        "画像设置完成！" + formatProfile(c.profile());
                    case ProfileGuidanceAgent.GuidanceResponse.ExistingProfile e ->
                        "您已有投资画像：" + formatProfile(e.profile());
                    case ProfileGuidanceAgent.GuidanceResponse.Error e ->
                        "错误：" + e.message();
                };
            }

            private static String formatProfile(InvestorProfile p) {
                return String.format("\n风险承受能力：%s\n投资期限：%s\n投资风格：%s\n资金规模：%.0f万元",
                    p.riskTolerance().label(),
                    p.horizon().label(),
                    p.style().label(),
                    p.totalCapital());
            }
        }

        record RecommendationsResponse(
            String text,
            List<StyleBasedStockPicker.StockRecommendation> recommendations
        ) implements ChatResponse {}

        record ErrorResponse(String text) implements ChatResponse {}

        // Factory methods
        static ChatResponse text(String text) {
            return new TextResponse(text);
        }

        static ChatResponse diagnosis(String text, DiagnosisResult result) {
            return new DiagnosisResponse(text, result);
        }

        static ChatResponse diagnosisStreaming(String text, String code, Market market, String streamUrl) {
            return new DiagnosisStreamingResponse(text, code, market, streamUrl);
        }

        static ChatResponse profileGuidance(ProfileGuidanceAgent.GuidanceResponse guidance) {
            return new ProfileGuidanceResponse(guidance);
        }

        static ChatResponse recommendations(String text,
                                           List<StyleBasedStockPicker.StockRecommendation> recs) {
            return new RecommendationsResponse(text, recs);
        }

        static ChatResponse error(String text) {
            return new ErrorResponse(text);
        }
    }
}
