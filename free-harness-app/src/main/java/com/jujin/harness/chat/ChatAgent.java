package com.jujin.harness.chat;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.DiagnosisResult;
import com.jujin.harness.analyst.LlmClient;
import com.jujin.harness.analyst.store.DiagnosisStoreV2;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.TickerNormalizer;
import com.jujin.harness.data.ability.Ability;
import com.jujin.harness.data.ability.AbilityRegistry;
import com.jujin.harness.data.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.data.ability.AgentSpec;
import com.jujin.harness.data.tools.ToolRuntime;
import com.jujin.harness.profile.InvestorProfile;
import com.jujin.harness.profile.ProfileGuidanceAgent;
import com.jujin.harness.profile.StyleBasedStockPicker;
import com.jujin.harness.profile.StyleMatcher;
import com.jujin.harness.profile.UserProfileStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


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
    private final LlmClient chatLlm;
    private final AbilityRegistry abilities;
    private final ToolRuntime toolRuntime;

    /** Chat = 第二个显式 Agent：一般对话可动用行情搜索/联网核验/MCP 外部工具。 */
    static final AgentSpec SPEC = AgentSpec.of("chat", "对话助手",
        List.of("market-data", "web-research", "mcp-external"));

    @com.jujin.freeway.ioc.annotation.Inject
    public ChatAgent(
        IntentClassifier intentClassifier,
        AnalyseGraph analyseGraph,
        ProfileGuidanceAgent profileGuidanceAgent,
        StyleBasedStockPicker stockPicker,
        StyleMatcher styleMatcher,
        UserProfileStore profileStore,
        ChatMemory chatMemory,
        DiagnosisStoreV2 diagnosisStore,
        @com.jujin.freeway.ioc.annotation.Inject("fast") LlmClient chatLlm,
        AbilityRegistry abilities,
        ToolRuntime toolRuntime
    ) {
        this.intentClassifier = intentClassifier;
        this.analyseGraph = analyseGraph;
        this.profileGuidanceAgent = profileGuidanceAgent;
        this.stockPicker = stockPicker;
        this.styleMatcher = styleMatcher;
        this.profileStore = profileStore;
        this.chatMemory = chatMemory;
        this.diagnosisStore = diagnosisStore;
        this.chatLlm = chatLlm;
        this.abilities = abilities;
        this.toolRuntime = toolRuntime;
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

            // 2. 需要澄清的消息也进 general chat — LLM 比固定文案更会澄清，
            //    且顺带获得工具核验能力（generateClarification 已无消费者）
            if (classification.needsClarification()) {
                ChatResponse response = handleGeneralChat(userMessage(sessionId));
                if (response.text() != null) {
                    chatMemory.addMessage(sessionId, ChatMessage.assistant(response.text()));
                }
                return response;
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
            // 未识别意图也进 general chat — LLM+工具兜底比固定文案体感好得多
            default -> handleGeneralChat(userMessage(sessionId));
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
        String streamUrl = "/api/analysis/%s/stream?mode=light&investStyle=momentum".formatted(code);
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
    /**
     * 一般对话 — 接 LLM 工具循环（概念模型第二个显式 Agent）。
     * 消息里出现 6 位代码时注入 code 绑定，资金流等个股工具才进面。
     */
    private ChatResponse handleGeneralChat(String message) {
        toolRuntime.resetRun();
        var run = new java.util.LinkedHashMap<String, Object>();
        run.put("market", Market.CN);
        String code = extractCode(message);
        if (code != null) run.put("code", code);

        ToolFace face = abilities.resolve(SPEC, Ability.Bindings.of(run));
        if (face.tools().isEmpty()) {
            return ChatResponse.text("您好！我是智能选股助手，可以帮您：\n" +
                "1. 诊断股票 - 输入股票代码\n" +
                "2. 设置画像 - 说\"帮我设置投资画像\"\n" +
                "3. 获取推荐 - 说\"推荐股票\"");
        }

        var usedTools = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        try {
            LlmClient.ToolExecutor executor = (toolName, args) -> {
                usedTools.add(toolName);
                return toolRuntime.dispatch(face, toolName, args);
            };
            JsonObject t = chatLlm.chatWithTools(
                chatPrompt(face), message, face.tools(), executor, 3);
            String reply = t.getString("reply");
            if (reply == null || reply.isBlank()) reply = t.toString();
            if (usedTools.stream().anyMatch(n -> n.startsWith("web_"))) {
                reply += "\n\n\ud83d\udd0d 以上信息已经联网核验。";
            }
            return ChatResponse.text(reply);
        } catch (com.jujin.harness.data.tools.ToolRuntime.AbortedException e) {
            LOG.warn("Chat tool loop aborted by guard: {}", e.getMessage());
            return ChatResponse.text("检测到工具调用异常循环，已中止本次回答。请换个问法，或直接输入股票代码进行诊断。");
        } catch (Exception e) {
            LOG.error("General chat failed: {}", e.getMessage());
            return ChatResponse.text("抱歉，这次没能好好回答您（" + e.getMessage() + "）。"
                + "您可以输入股票代码进行诊断，或说\"帮我设置投资画像\"。");
        }
    }

    /** 消息中的 6 位 A 股代码（有的话注入 bindings，个股工具才进面）。 */
    private static String extractCode(String message) {
        if (message == null) return null;
        var m = java.util.regex.Pattern.compile("\\b([0-9]{6})\\b").matcher(message);
        while (m.find()) {
            String norm = TickerNormalizer.normalize(m.group(1), Market.CN);
            if (!norm.isEmpty()) return norm;
        }
        return null;
    }

    private static String chatPrompt(ToolFace face) {
        var sb = new StringBuilder();
        sb.append("你是 free-harness 的智能选股助手，用中文与用户对话。你可以调用工具获取实时数据。\n");
        sb.append("规则：\n");
        sb.append("- 涉及实时/近期信息的回答必须先用工具核验，不要凭记忆编造\n");
        sb.append("- 引用网络信息时注明来源（标题或域名）\n");
        sb.append("- 回答保持简洁；用户想深入诊股时引导他输入股票代码\n");
        sb.append("\n可用工具：\n");
        for (var t : face.tools()) {
            sb.append("- ").append(t.name()).append(": ").append(t.description()).append('\n');
        }
        return sb.toString();
    }

    /**
     * 生成澄清提示
     */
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
              .append(" (评分: ").append("%.1f".formatted(rec.score())).append(")\n")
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

    /** 只有 A 股一种市场（港股/美股已移除）。 */
    private Market determineMarket(String code) {
        return Market.CN;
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
                return "\n风险承受能力：" + p.riskTolerance().label()
                    + "\n投资期限：" + p.horizon().label()
                    + "\n投资风格：" + p.style().label()
                    + "\n资金规模：" + Math.round(p.totalCapital().doubleValue()) + "万元";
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
