package com.jujin.harness.app.chat;
import com.jujin.harness.app.diagnosis.DiagnosisRunService;
import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.app.chat.session.ChatSessionRepository;
import com.jujin.harness.app.chat.subagent.SubagentProfile;
import com.jujin.harness.app.chat.subagent.SubagentTaskManager;
import com.jujin.harness.app.chat.program.ProgramInboxStore;
import com.jujin.harness.app.chat.subagent.SubagentResult;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.infra.document.DocumentChunkStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.approval.ApprovalScope;
import com.jujin.harness.agent.tool.ToolRuntime;
import com.jujin.harness.app.goal.Goal;
import com.jujin.harness.app.goal.GoalStore;
import com.jujin.harness.app.profile.InvestorProfile;
import com.jujin.harness.app.profile.ProfileGuidanceAgent;
import com.jujin.harness.app.profile.StyleBasedStockPicker;
import com.jujin.harness.app.profile.UserProfileStore;
import java.util.ArrayList;
import java.io.IOException;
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
    /** 当前请求的显式账户；null 时回退 userId→account 映射。 */
    private final ThreadLocal<String> requestAccount = new ThreadLocal<>();

    private final IntentClassifier intentClassifier;
    private final ProfileGuidanceAgent profileGuidanceAgent;
    private final StyleBasedStockPicker stockPicker;
    private final UserProfileStore profileStore;
    private final ChatSessionRepository chatMemory;
    private final ChatAttachments attachments;
    private final com.jujin.harness.infra.memory.MemoryStore memoryStore;
    private final SessionConsolidator consolidator;
    private final JsonlDiagnosisStore diagnosisStore;
    private final LlmClient chatLlm;
    private final com.jujin.harness.app.diagnosis.DiagnosisRunService diagnosisRunService;
    private final AbilityRegistry abilities;
    private final ToolRuntime toolRuntime;
    private final com.jujin.harness.market.store.CachedDataReader localDataStore;
    /** 会话运行控制：准入/停止/插话/排队（Phase 4 抽出，行为与内联版一致）。 */
    private final ChatRunCoordinator coordinator = new ChatRunCoordinator();
    /** 审批侧状态：挂起单/模式与记忆/决策审计（B3a 抽出，行为与内联版一致）。 */
    private final ChatApprovalService approvals = new ChatApprovalService();
    private final GoalStore goals;
    /** 异步子代理任务（C5）；可空（测试/嵌入）。清空会话时级联取消。 */
    private final SubagentTaskManager subagentTasks;
    /** 程序通知收件箱（C7a）；可空（测试/嵌入）。clearSession 级联清理。 */
    private final ProgramInboxStore programInbox;
    private final DocumentChunkStore documentChunks;

    /** 可选字段注入（老式单测手工 new ChatAgent 时为 null → 保留 momentum 默认）。 */
    @com.jujin.freeway.ioc.annotation.Inject
    private com.jujin.harness.market.store.AccountStore accountStore;
    /** sessions 根（运行旁路日志/附件/块 sidecar 共用；null = 不落盘）。 */
    private final java.nio.file.Path sessionsDir;
    /** 运行旁路 journal 生命周期（B3b 抽出；sessionsDir=null 时全部 no-op）。 */
    private final ChatJournalService journals;
    /** 审批续跑入口编排（B3c 抽出；引擎续跑仍由本类回调）。 */
    private final ChatResumeCoordinator resumeCoordinator;
    /** 读路径 sidecar 对账的独立标记；不得占用协调器的运行槽位。 */
    private final java.util.Set<String> sidecarReconciling =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 缺省 chat 用户——没显式 userId 的请求都归到 local（对应 account_store 同名账户）。 */
    public static final String DEFAULT_USER_ID = "local";

    /** 附件跨轮窗口（轮数）——追问"报告里 ROE 多少"不带附件也能续读最近附件。 */
    static final int RECENT_ATTACHMENT_WINDOW = 3;

    /** 历史回放策略（块类型选择 + 预算）。 */
    private final ChatReplayPolicy replayPolicy = ChatReplayPolicy.defaults();
    /** 多轮分层策略（最近完整 / 之后摘要 / 更早结论）。 */
    private final ChatHistoryPolicy historyPolicy = ChatHistoryPolicy.defaults();
    /** 工具结果全文 sidecar（ToolResult.detailRef 的落地）。 */
    private ChatBlockStore blockStore;

    /**
     * Chat = 核心研究面：91 个核心工具（含默认开启的 web_search/web_fetch；开关走
     * /api/settings/web）+ MCP 元工具。
     *
     * <p>长尾能力（回测标定、数据补采/重建、系统自检、艾古专项、反思/记忆列表）不常驻
     * 工具面；研究型对话可用 runner 注入的 {@code tool_search}/{@code tool_invoke}
     * 按需检索并执行只读长尾工具（写操作仍需正常审批）。其余由 UI/TUI 或专门 Agent 承担；
     * 能力池里仍完整保留，AgentSpec 只是“本次选择”。
     */
    public static final AgentSpec SPEC = new AgentSpec("chat", "对话助手",
        List.of("quotes", "market-data", "fundamentals", "web-research", "diagnosis-history", "diagnosis-run",
            "batch-analyze", "portfolio", "research", "brief", "research-reports", "macro", "moneyflow",
            "research-schedule", "memory", "goal", "loop", "subagent", "profile",
            "factor-lab", "factor-run",
            "data-router", "invalidation", "screen", "fundamental-screen",
            "aigu-framework", "strategy-screen", "tui-commands",
            "ops-status", "mcp-external"),
        java.util.Set.of(
            // 数据面：data_status/ensure_data/backfill_data/get_job_status 在对话面；
            // backfill_data 为写操作，由 owner 审批策略触发 HITL 确认
            "rebuild_periods", "sync_events", "audit_events",
            // 行情/研究长尾
            "refresh_data",
            // 维护类动作（不占对话面）
            "reflect_diagnosis", "get_sentiment",
            // 系统自检（audit_price_factors 属数据域；画像工具由 profile 能力提供）
            "get_system_status", "audit_price_factors"),
        "", "");

    @com.jujin.freeway.ioc.annotation.Inject
    public ChatAgent(
        IntentClassifier intentClassifier,
        ProfileGuidanceAgent profileGuidanceAgent,
        StyleBasedStockPicker stockPicker,
        UserProfileStore profileStore,
        ChatSessionRepository chatMemory,
        com.jujin.harness.infra.memory.MemoryStore memoryStore,
        SessionConsolidator consolidator,
        JsonlDiagnosisStore diagnosisStore,
        @com.jujin.freeway.ioc.annotation.Inject("fast") LlmClient chatLlm,
        AbilityRegistry abilities,
        ToolRuntime toolRuntime,
        com.jujin.harness.market.store.CachedDataReader localDataStore,
        com.jujin.harness.app.diagnosis.DiagnosisRunService diagnosisRunService,
        GoalStore goals,
        DocumentChunkStore documentChunks,
        @com.jujin.freeway.ioc.annotation.Symbol("${chat.session.persist:true}") boolean sessionPersist,
        SubagentTaskManager subagentTasks,
        ProgramInboxStore programInbox
    ) {
        this.intentClassifier = intentClassifier;
        this.profileGuidanceAgent = profileGuidanceAgent;
        this.stockPicker = stockPicker;
        this.profileStore = profileStore;
        this.chatMemory = chatMemory;
        this.consolidator = consolidator;
        this.memoryStore = memoryStore;
        this.diagnosisStore = diagnosisStore;
        this.chatLlm = chatLlm;
        this.abilities = abilities;
        this.toolRuntime = toolRuntime;
        this.localDataStore = localDataStore;
        this.diagnosisRunService = diagnosisRunService;
        this.goals = goals;
        this.subagentTasks = subagentTasks;
        this.programInbox = programInbox;
        this.documentChunks = documentChunks;
        this.sessionsDir = sessionPersist
            ? com.jujin.harness.kernel.DataLayout.sessionsDir() : null;
        this.journals = new ChatJournalService(sessionsDir);
        this.resumeCoordinator = new ChatResumeCoordinator(
            approvals, journals, coordinator, chatMemory, DEFAULT_USER_ID,
            this::approvalResponse, this::rememberAssistant, this::maybeStartQueued,
            this::resumeEngine);
        this.attachments = new ChatAttachments(sessionsDir);
        this.blockStore = new ChatBlockStore(sessionsDir);
    }

    /** 兼容旧调用（无异步子代理管理器 / 通知收件箱）。 */
    public ChatAgent(
        IntentClassifier intentClassifier,
        ProfileGuidanceAgent profileGuidanceAgent,
        StyleBasedStockPicker stockPicker,
        UserProfileStore profileStore,
        ChatSessionRepository chatMemory,
        com.jujin.harness.infra.memory.MemoryStore memoryStore,
        SessionConsolidator consolidator,
        JsonlDiagnosisStore diagnosisStore,
        LlmClient chatLlm,
        AbilityRegistry abilities,
        ToolRuntime toolRuntime,
        com.jujin.harness.market.store.CachedDataReader localDataStore,
        com.jujin.harness.app.diagnosis.DiagnosisRunService diagnosisRunService,
        GoalStore goals,
        DocumentChunkStore documentChunks,
        boolean sessionPersist
    ) {
        this(intentClassifier, profileGuidanceAgent, stockPicker, profileStore, chatMemory,
            memoryStore, consolidator, diagnosisStore, chatLlm, abilities, toolRuntime,
            localDataStore, diagnosisRunService, goals, documentChunks, sessionPersist,
            null, null);
    }

    /** 兼容旧调用（无通知收件箱）。 */
    public ChatAgent(
        IntentClassifier intentClassifier,
        ProfileGuidanceAgent profileGuidanceAgent,
        StyleBasedStockPicker stockPicker,
        UserProfileStore profileStore,
        ChatSessionRepository chatMemory,
        com.jujin.harness.infra.memory.MemoryStore memoryStore,
        SessionConsolidator consolidator,
        JsonlDiagnosisStore diagnosisStore,
        LlmClient chatLlm,
        AbilityRegistry abilities,
        ToolRuntime toolRuntime,
        com.jujin.harness.market.store.CachedDataReader localDataStore,
        com.jujin.harness.app.diagnosis.DiagnosisRunService diagnosisRunService,
        GoalStore goals,
        DocumentChunkStore documentChunks,
        boolean sessionPersist,
        SubagentTaskManager subagentTasks
    ) {
        this(intentClassifier, profileGuidanceAgent, stockPicker, profileStore, chatMemory,
            memoryStore, consolidator, diagnosisStore, chatLlm, abilities, toolRuntime,
            localDataStore, diagnosisRunService, goals, documentChunks, sessionPersist,
            subagentTasks, null);
    }

    /**
     * 处理用户消息
     *
     * @param userId 用户ID
     * @param userMessage 用户消息
     * @return 回复消息
     */
    public ChatResponse chat(String userId, String userMessage) {
        return chat(userId, userMessage, null, null, null);
    }

    public ChatResponse chat(String userId, String userMessage, ChatListener listener) {
        return chat(userId, userMessage, listener, null, null);
    }

    public ChatResponse chat(String userId, String userMessage, ChatListener listener,
                             String sessionIdOverride) {
        return chat(userId, userMessage, listener, sessionIdOverride, null);
    }

    /**
     * 对话过程实时事件（POST /api/chat/stream SSE 面；GET 兼容）——工具调用的渐进可见。
     * 实现 TC：回调必须容错（SSE 断连等异常不得打断对话主流程）。
     */
    public interface ChatListener {
        void onToolUse(com.jujin.harness.agent.runner.AgentRunner.ToolUse use);

        /** 答案 token 增量（流式渲染）；缺省忽略——实现方按需覆盖。 */
        default void onDelta(String delta) { }

        /** 最终回答轮 token 用量（cache 命中率观测面）；缺省忽略。 */
        default void onUsage(com.jujin.harness.agent.runner.LlmUsage usage) { }
    }

    /**
     * attachmentIds 非空 → 附件上下文随本轮注入（文档抽文本、图片走多模态 parts）。
     * 附件内容不落会话历史——可见消息只带 📎 名称行。
     */
    public ChatResponse chat(String userId, String userMessage, ChatListener listener,
                             String sessionIdOverride, java.util.List<String> attachmentIds) {
        return chat(userId, userMessage, listener, sessionIdOverride, attachmentIds, null);
    }

    /** 带显式账户的入口：Web 活动账户与工具/诊断共用同一账户。 */
    public ChatResponse chat(String userId, String userMessage, ChatListener listener,
                             String sessionIdOverride, java.util.List<String> attachmentIds,
                             String accountId) {
        return chat(userId, userMessage, listener, sessionIdOverride, attachmentIds, accountId,
            () -> false);
    }

    /**
     * 带外部取消令牌的入口（ACP 等宿主用）：在抢到运行位后、执行前再检查一次，
     * 覆盖“调用方检查取消 → 抢运行位”之间的窗口。
     */
    public ChatResponse chat(String userId, String userMessage, ChatListener listener,
                             String sessionIdOverride, java.util.List<String> attachmentIds,
                             String accountId,
                             java.util.function.BooleanSupplier cancelled) {
        requestAccount.set(accountId == null || accountId.isBlank() ? null : accountId.strip());
        try {
            return chatInternal(userId, userMessage, listener, sessionIdOverride, attachmentIds,
                cancelled == null ? () -> false : cancelled);
        } finally {
            requestAccount.remove();
        }
    }

    private ChatResponse chatInternal(String userId, String userMessage, ChatListener listener,
                                      String sessionIdOverride, java.util.List<String> attachmentIds,
                                      java.util.function.BooleanSupplier cancelled) {
        String account = effectiveAccount(userId);
        String sessionId;
        if (sessionIdOverride != null && !sessionIdOverride.isBlank()) {
            sessionId = chatMemory.useSession(userId, account, sessionIdOverride);
            if (sessionId == null) {
                return ChatResponse.error("会话不存在或不属于当前用户/账户: " + sessionIdOverride);
            }
        } else {
            sessionId = chatMemory.getOrCreateSession(userId, account);
        }
        if (programInbox != null) programInbox.openSession(sessionId);   // 重新活跃：恢复通知
        if (toolRuntime != null) toolRuntime.setSessionId(sessionId);
        try {

        // 会话受理：有未决审批或已有运行流时拒绝新输入——避免两个 run 共享同一 history/工具状态。
        var pending = approvals.pending(sessionId);
        if (!pending.isEmpty()) {
            int waitCards = pending.stream().mapToInt(x -> x.undecided().size()).sum();
            return ChatResponse.busy(sessionId, waitCards,
                "当前会话有未决的工具审批，请先处理审批卡，或先停止本次任务。");
        }
        var run = coordinator.tryAcquire(sessionId);
        if (run == null) {
            return ChatResponse.busy(sessionId, 0,
                "上一条消息还在处理中，请稍候，或先停止本次任务。");
        }
        coordinator.setCurrent(run);
        if (cancelled.getAsBoolean()) {
            run.cancel();
            coordinator.clearCurrent();
            run.close();
            maybeStartQueued(sessionId);
            return ChatResponse.error("已取消", "cancelled");
        }
        ChatRunJournal journal = null;
        try {
            run.bind(Thread.currentThread());

        // 附件解析：显式携带 → 注入全预算并记入窗口；未携带 → 会话窗口续注入（预算逐轮减半）
        chatMemory.bumpTurn(sessionId);
        java.util.List<ChatAttachments.Attachment> attachments =
            attachments().load(userId, attachmentIds);
        int docBudget = ChatAttachments.DOC_EXTRACT_BUDGET;
        if (!attachments.isEmpty()) {
            chatMemory.noteAttachments(sessionId,
                attachments.stream().map(ChatAttachments.Attachment::id).toList());
        } else {
            var carried = chatMemory.recentAttachments(sessionId);
            int since = chatMemory.attachmentsTurnsSince(sessionId);
            if (!carried.isEmpty() && since <= RECENT_ATTACHMENT_WINDOW) {
                attachments = attachments().load(userId, carried);
                docBudget = Math.max(1500, ChatAttachments.DOC_EXTRACT_BUDGET >> since);
            } else if (!carried.isEmpty()) {
                chatMemory.noteAttachments(sessionId, java.util.List.of());   // 窗口外清位
            }
        }

        LOG.info("Chat request from user {}, session {}: {} (attachments={})",
            userId, sessionId, userMessage, attachments.size());

        // 运行旁路日志：流式增量/工具轨迹落 NDJSON；崩溃后可恢复部分回答
        journal = journals.start(sessionId, userId, userMessage);
        listener = journals.wrap(journal, listener);

        // 保存用户消息到历史（可见消息带 📎 名称行；附件内容本身不落盘）
        String displayMessage = userMessage
            + (attachments.isEmpty() ? "" : "\n\n📎 " + attachments.stream()
                .map(ChatAttachments.Attachment::name).reduce((a, b) -> a + ", " + b).orElse(""));
        appendMessage(sessionId, ChatMessage.user(displayMessage));

        try {
            // 1. 意图识别
            IntentClassifier.Classification classification = intentClassifier.classify(userMessage);

            LOG.debug("Intent classified: {} (confidence: {})",
                classification.intent(), classification.confidence());

            // 2. 需要澄清的消息也进 general chat — LLM 比固定文案更会澄清，
            //    且顺带获得工具核验能力（generateClarification 已无消费者）
            if (classification.needsClarification()) {
                ChatResponse response = handleGeneralChat(
                    sessionId, userMessage(sessionId), listener, attachments, docBudget);
                rememberAssistant(sessionId, response);
                return response;
            }

            // 2.05 显式「完整/深度诊断」的上下文续句：用户上一句被问“要不要完整诊断”，
            // 这一句只说“好的，做一次完整的诊断”时没有 code。分类器会因此落
            // clarification，然后走 LLM+run_diagnosis（默认 light，depth 不保证）。
            // 若上一轮 assistant 消息恰有一个股票代码，就续上它走正式 DAG 直达路径。
            if (classification.needsClarification()
                    && isDeepDiagnosisRequest(userMessage)) {
                String contextCode = recentAssistantCode(chatMemory.getMessages(sessionId));
                if (contextCode != null) {
                    ChatResponse deep = handleDeepDiagnosis(contextCode, determineMarket(contextCode),
                        sessionId, attachments, account);
                    rememberAssistant(sessionId, deep);
                    return deep;
                }
            }

            // 2.1 批量分析意图（批量分析/批量诊断/全部自选…）→ 普通 agent 循环，
            //     **绝不进 handleRecommendation**：分类器已把它归为 CHAT（在推荐词之前判定），
            //     这里只留日志便于真机核对"确实走的是工具循环"。
            if (BatchIntent.isBatchAnalysis(userMessage)) {
                LOG.info("Batch-analysis intent detected — routing to agent loop (batch_analyze)");
            }

            // 2.4 数据维护意图（补数据/回填/补到某年）→ 普通 agent 循环 + 维护提示，
            //     **不进诊断**：实测「把 002717 补到 2015 年」被分类成 DIAGNOSIS，
            //     跑完整 PM 诊断也从没调用 backfill_data。
            if (DataIntent.isDataMaintenance(userMessage)) {
                LOG.info("Data-maintenance intent detected — routing to agent loop (not diagnosis)");
                ChatResponse response = handleGeneralChat(
                    sessionId, userMessage, listener, attachments, docBudget);
                rememberAssistant(sessionId, response);
                return response;
            }

            // 2.5 显式「深度诊断」→ 正式 DAG（落账本、含投资计划/仓位）
            if (isDeepDiagnosisRequest(userMessage)
                    && classification.intent() == IntentClassifier.Intent.DIAGNOSIS) {
                String code = (String) classification.entities().get("code");
                if (code != null && !code.isBlank()) {
                    ChatResponse deep = handleDeepDiagnosis(code, determineMarket(code), sessionId, attachments, account);
                    rememberAssistant(sessionId, deep);
                    return deep;
                }
            }

            // 3. 路由到相应处理器
            ChatResponse response = routeIntent(userId, sessionId, classification, listener, attachments, docBudget);

            // 4. 保存助手回复到历史——有块序列就写块（block delta），否则纯文本。
            // 审批卡是 UI 运行态，不写历史：刷新后由 /hitl/pending 重建交互卡，
            // 否则历史里的审批文本会和恢复卡重复，也会污染下一轮历史配对。
            rememberAssistant(sessionId, response);

            return response;

        } catch (Exception e) {
            if (isCancelled()) {
                var stopped = ChatResponse.text("已停止本次回答。");
                rememberAssistant(sessionId, stopped);
                return stopped;
            }
            LOG.error("Error processing chat message: {}", e.getMessage(), e);
            String errorMsg = "抱歉，处理您的消息时出现错误：" + e.getMessage();
            appendMessage(sessionId, ChatMessage.assistant(errorMsg));
            return ChatResponse.error(errorMsg,
                com.jujin.harness.diagnosis.LlmErrors.code(
                    com.jujin.harness.diagnosis.LlmErrors.classify(e)));
        }
        } finally {
            journals.finish(journal, sessionId, run.lastAppendPersisted(),
                run.suspended());
            Thread.interrupted();   // 清掉 stop() 留下的中断位，避免污染复用的服务线程
            coordinator.clearCurrent();
            run.close();
            reconcileSidecars(sessionId);
            maybeStartQueued(sessionId);
        }
        } finally {
            if (toolRuntime != null) toolRuntime.clearSessionId();
        }
    }

    /**
     * 根据意图路由到相应处理器
     */
    private ChatResponse routeIntent(String userId, String sessionId,
                                     IntentClassifier.Classification classification,
                                     ChatListener listener,
                                     java.util.List<ChatAttachments.Attachment> attachments,
                                     int docBudget) {
        return switch (classification.intent()) {
            case DIAGNOSIS -> handleDiagnosis(userId, classification, listener, attachments);
            // 无在途引导会话的"画像意图"= 分类器误路由（裸关键字劫持）→ 回落对话
            case PROFILE_GUIDANCE -> profileGuidanceAgent.hasActiveSession(userId)
                ? handleProfileGuidance(userId, classification)
                : handleGeneralChat(sessionId, userMessage(sessionId), listener, attachments, docBudget);
            case STOCK_RECOMMENDATION -> handleRecommendation(userId);
            // 行情/新闻/搜索/自选已在分类器归并为 CHAT（工具循环自主处理）
            case CHAT -> handleGeneralChat(sessionId, userMessage(sessionId), listener, attachments, docBudget);
            // 未识别意图也进 general chat — LLM+工具兜底比固定文案体感好得多
            default -> handleGeneralChat(sessionId, userMessage(sessionId), listener, attachments, docBudget);
        };
    }

    /**
     * 处理诊股请求 — 当日已有正式诊断则回显；否则走 PM 编排（不跑 DAG、不落账本）。
     *
     * <p>路由原则（2026-11-08）：
     * <ul>
     *   <li>随口"分析下 X" → PM 编排：PM 自己决定查什么数据、问哪几个分析师</li>
     *   <li>明确要"深度/完整诊断" → 正式 DAG（投资计划 + 仓位 + 复盘序列）</li>
     * </ul>
     */
    private ChatResponse handleDiagnosis(String userId, IntentClassifier.Classification classification,
                                         ChatListener listener,
                                         java.util.List<ChatAttachments.Attachment> attachments) {
        String code = (String) classification.entities().get("code");
        if (code == null || code.isBlank()) {
            return ChatResponse.text("请问您想诊断哪只股票？请提供股票代码或名称。");
        }

        Market market = determineMarket(code);

        // 当日已有「正式诊断」才回显——历史结论（上周/上月）必须重新分析，
        // 不能当成今天的结果（loadLatest 是"最近一次"语义，见 loadToday 注释）
        // 同日报表只回显“没有新材料”的追问；带附件重问必须重跑，不能拿旧报告冒充。
        // 显式账户请求一律不复用同日正式报告：正式报告没有账户归属字段，
        // 切换账户后复用会把 A 的结论展示给 B（审计 P3 #21）。无账户的 TUI 保留回显。
        boolean hasNewMaterial = attachments != null && !attachments.isEmpty();
        boolean explicitAccount = requestAccount.get() != null && !requestAccount.get().isBlank();
        Optional<Map<String, Object>> existing = shouldReuseSameDayReport(hasNewMaterial, explicitAccount)
            ? diagnosisStore.loadToday(code, market, "trend") : Optional.empty();
        if (existing.isPresent()) {
            Map<String, Object> diag = existing.get();
            String report = formatDiagnosisResultFromMap(code, diag);
            LOG.info("Returning existing diagnosis for {}", code);
            return ChatResponse.text("📊 " + code + " 的当日诊断结果：\n\n" + report);
        }

        // 对话诊股 → PM 编排（不跑 DAG；结果落账本但标记 orchestration=pm-loop，
        // 不进正式序列——批量诊断/当日回显/复盘只认 DAG 记录）。
        // 用户要的是"听听你怎么看"，不是一份 23 节点的正式诊断：PM 自己决定查什么数据、
        // 问哪几个分析师，几秒到几十秒出结论。正式诊断（含投资计划/交易计划/仓位/
        // 复盘序列）走 /api/analysis/{code} 或说"深度诊断"。
        LOG.info("PM-loop diagnosis for {} ({})", code, market);

        // 附件 → 看图诊股（2026-11-14）：截图转 image_url parts，文档抽文本随轮注入。
        // 附件随"分析下 600519"进 PM 循环（显式携带或会话窗口续注入均可达）。
        var imageDataUrls = new java.util.ArrayList<String>();
        var docText = new StringBuilder();
        if (attachments != null) {
            for (var a : attachments) {
                if ("image".equals(a.kind()) && imageDataUrls.size() < ChatAttachments.MAX_IMAGES) {
                    try { imageDataUrls.add(ChatAttachments.imageDataUrl(a)); }
                    catch (Exception e) { LOG.warn("诊断附件图片编码失败 {}: {}", a.name(), e.getMessage()); }
                } else if (docText.length() < 8000) {
                    docText.append(ChatAttachments.extractText(a, 8000 - docText.length())).append("\n\n");
                }
            }
        }

        // 2026-11-18 收口修整（审计 P0-2 护栏）：走 DiagnosisRunService（防重/缓存/
        // 账本三件套统一）。图片经 Request.imageDataUrls 透传（此前构造后丢弃——
        // 看图诊股静默丢失）。useCache=true：当日同配置重复问询命中指纹缓存
        // （数据更新→指纹变→自动重跑）。
        String styleName = profileStore.load(userId)
            .map(p -> p.style() != null ? p.style().name() : "value").orElse("value");
        var outcome = diagnosisRunService.run(new com.jujin.harness.app.diagnosis.DiagnosisRunService.Request(
            market, code, com.jujin.harness.diagnosis.InvestStyleProfile.of(styleName),
            "pm-loop", effectiveAccount(userId), null,
            docText.isEmpty() ? null : docText.toString(), true,
            imageDataUrls.isEmpty() ? null : imageDataUrls,
            listener == null ? null : use -> {
                try { listener.onToolUse(use); } catch (Exception ignored) { }
            }));
        // 缓存命中：条目 Map 直接走既有格式化；新跑：完整 DiagnosisResult
        String body;
        if (outcome.isCached()) {
            body = formatDiagnosisResultFromMap(code, outcome.cached().get());
        } else {
            var r = outcome.result();
            body = com.jujin.harness.diagnosis.store.DiagnosisSummaryFormatter.format(
                toBriefMap(r), 0);
        }
        String degradedNote = outcome.result() != null && outcome.result().degraded()
            ? "\n⚠️ 本次结果不完整（" + String.join(", ", outcome.result().failedNodes())
              + "）——如需完整诊断请回复「深度诊断 " + code + "」"
            : "\n💡 需要正式诊断（含投资计划/仓位/复盘跟踪）请回复「深度诊断 " + code + "」";
        return ChatResponse.text("📊 " + code + " 的快速分析：\n\n" + body + degradedNote);

    }

    /** 显式账户优先，未传时保持旧 userId→account 映射。 */
    private String effectiveAccount(String userId) {
        String explicit = requestAccount.get();
        return explicit != null && !explicit.isBlank()
            ? explicit : SessionConsolidator.accountOf(userId);
    }

    /** 无新材料且无显式账户时才复用同日正式报告；显式账户可能属于另一账户。 */
    static boolean shouldReuseSameDayReport(boolean hasNewMaterial, boolean explicitAccount) {
        return !hasNewMaterial && !explicitAccount;
    }

    /** 用户是否明确要正式诊断（深度/完整/出报告/带计划）——否则走 PM 编排。 */
    private static boolean isDeepDiagnosisRequest(String message) {
        if (message == null) return false;
        return message.contains("深度诊断") || message.contains("完整诊断")
            || message.contains("正式诊断") || message.contains("出报告")
            || message.contains("投资计划") || message.contains("仓位建议");
    }

    private static final java.util.regex.Pattern SIX_DIGIT_CODE =
        java.util.regex.Pattern.compile("(?<!\\d)\\d{6}(?!\\d)");

    /**
     * 紧邻上一轮 assistant 文本中的唯一 6 位代码；有多个则视为不确定返回 null。
     * 用于省略主语的“完整诊断”续句，不得从多只股票的对比回答里随便挑一只。
     */
    static String recentAssistantCode(List<ChatMessage> messages) {
        if (messages == null) return null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage m = messages.get(i);
            if (m.role() != ChatMessage.Role.ASSISTANT) continue;
            String text = m.content();
            if (text == null || text.isBlank()) return null;
            var codes = new java.util.LinkedHashSet<String>();
            var matcher = SIX_DIGIT_CODE.matcher(text);
            while (matcher.find()) {
                String code = TickerNormalizer.normalize(matcher.group(), Market.CN);
                if (!code.isEmpty()) codes.add(code);
            }
            return codes.size() == 1 ? codes.iterator().next() : null;
        }
        return null;
    }

    // intentStyleContext 已删（审计 2026-11-18 P0-2：quick 收口后画像风格经
    // InvestStyleProfile 直接进 Request，该方法再无调用方）

    /** DiagnosisResult → DiagnosisSummaryFormatter 需要的 Map 形状（复用同一摘要口径）。 */
    private static java.util.Map<String, Object> toBriefMap(
            com.jujin.harness.diagnosis.DiagnosisResult r) {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName());
        m.put("date", r.date());
        m.put("decision", r.decision() != null ? r.decision().name() : "HOLD");
        m.put("confidence", r.confidence());
        m.put("reasoning", r.reasoning());
        // 全字段（2026-11-17 与 DiagnosisSummaryFormatter.format 对齐——chat 诊断输出
        // 与命令式渲染同深度）
        m.put("position", r.position());
        m.put("keyFactor", r.keyFactor());
        m.put("invalidation", r.invalidation());
        m.put("confidenceBasis", r.confidenceBasis());
        m.put("degraded", String.valueOf(r.degraded()));
        return m;
    }

    /** 显式「深度诊断」意图 → 正式 DAG 诊断（落账本、有投资计划与仓位）。 */
    private ChatResponse handleDeepDiagnosis(String code, Market market, String sessionId,
                                            java.util.List<ChatAttachments.Attachment> attachments,
                                            String accountId) {
        String styleId = chatInvestStyle(accountId);
        String streamUrl = "/api/analysis/%s/stream?mode=full&investStyle=%s"
            .formatted(code, java.net.URLEncoder.encode(styleId, java.nio.charset.StandardCharsets.UTF_8));
        if (accountId != null && !accountId.isBlank()) {
            streamUrl += "&account=" + java.net.URLEncoder.encode(
                accountId, java.nio.charset.StandardCharsets.UTF_8);
        }
        // 附件随深度诊断进 DAG：文本暂存 + streamUrl 带 key（SSE 端点取回注入管线）。
        // 图片在 DAG 路径暂不支持（23 节点多为文本节点，无多模态消费面）——显式告知。
        if (attachments != null && !attachments.isEmpty()) {
            var docText = new StringBuilder();
            int images = 0;
            for (var a : attachments) {
                if ("image".equals(a.kind())) { images++; continue; }
                if (docText.length() < 8000)
                    docText.append(ChatAttachments.extractText(a, 8000 - docText.length())).append("\n\n");
            }
            if (docText.length() > 0) {
                String key = "dia_" + java.util.UUID.randomUUID().toString().replace("-", "");
                com.jujin.harness.diagnosis.DiagnosisAttachmentStash.put(key, docText.toString().strip());
                streamUrl += "&attachKey=" + key;
            }
            if (images > 0) {
                LOG.info("深度诊断忽略 {} 张图片（DAG 路径无多模态消费面）——如需看图分析请用对话诊股", images);
            }
        }
        return ChatResponse.diagnosisStreaming(
            "正在做完整诊断 " + code + "（含投资计划/仓位/复盘跟踪），请稍候...",
            code, market, streamUrl, sessionId);
    }

    /** chat DAG 直达路径沿用当前账户的 investStyle；无账户/读不到时保留旧 momentum default。 */
    private String chatInvestStyle(String accountId) {
        try {
            if (accountStore != null && accountId != null && !accountId.isBlank()) {
                var a = accountStore.account(accountId);
                if (a != null && a.investStyle() != null && !a.investStyle().isBlank()) {
                    return com.jujin.harness.diagnosis.InvestStyleProfile.of(a.investStyle()).id();
                }
            }
        } catch (Exception ignored) {
            // fall through to legacy default
        }
        return DEEP_DIAGNOSIS_STYLE;
    }

    /**
     * 深度诊断完成后把最终结果补写进发起会话（客户端在 SSE result 后调用）。
     *
     * <p>深度诊断本身走独立 `/api/analysis/{code}/stream`，ChatAgent 先把
     * “正在诊断…”写进历史后本轮就结束了；若不在结果落账后补一条，刷新会话
     * 只会看到“正在诊断…”，最终报告只存在于诊断账本/当前页面。
     *
     * @return true = 已写入或同一 code/date 已存在；false = 诊断未落账/会话不存在
     */
    public boolean recordDeepDiagnosis(String sessionId, String code) {
        if (sessionId == null || sessionId.isBlank()) return false;
        String normalized = TickerNormalizer.normalize(code, Market.CN);
        if (normalized.isBlank()) return false;
        var existing = chatMemory.getMessages(sessionId);
        if (existing.isEmpty() && chatMemory.userIdOf(sessionId) == null) {
            LOG.warn("深度诊断补写跳过：会话不存在或为空 session={} code={}", sessionId, normalized);
            return false;
        }
        var run = coordinator.tryAcquire(sessionId);
        if (run == null) {
            LOG.warn("深度诊断补写跳过：会话运行中 session={} code={}", sessionId, normalized);
            return false;
        }
        try {
            var diag = diagnosisStore.loadToday(normalized, Market.CN, DEEP_DIAGNOSIS_STYLE);
            if (diag.isEmpty()) {
                LOG.warn("深度诊断补写跳过：当日账本尚无记录 session={} code={}", sessionId, normalized);
                return false;
            }
            var d = diag.get();
            String date = String.valueOf(d.getOrDefault("date", ""));
            String prefix = "📊 " + normalized + " 完整诊断（" + date + "）";
            for (var message : existing) {
                if (message.role() == ChatMessage.Role.ASSISTANT
                    && message.content() != null && message.content().contains(prefix)) {
                    return true;   // 客户端重试/同日重复诊断幂等
                }
            }
            String body = com.jujin.harness.diagnosis.store.DiagnosisSummaryFormatter.format(d, 0, 0);
            appendMessage(sessionId, ChatMessage.assistant(prefix + "\n\n" + body));
            return true;
        } finally {
            run.close();
        }
    }

    /**
     * 后台 DAG 诊断完成/失败后，把一条助手消息写回发起会话（第 8 项审计修复）。
     *
     * <p>调用发生在未来完成线程：会话可能仍在跑生成最终回复的 chat run（同会话
     * 单飞）。此时短暂等待空闲后再写，避免和 run 的 history/journal 写入并发；
     * 会话已删除则放弃。返回 false 时调用方只记日志，仍可从诊断账本读结果。
     */
    public boolean appendAsyncDiagnosisMessage(String sessionId, String text) {
        if (sessionId == null || sessionId.isBlank() || text == null || text.isBlank()) return false;
        for (int attempt = 0; attempt < 25; attempt++) {
            if (chatMemory.userIdOf(sessionId) == null
                    && chatMemory.getMessages(sessionId).isEmpty()) {
                LOG.info("后台诊断通知跳过：会话不存在或已清空 session={}", sessionId);
                return false;
            }
            var run = coordinator.tryAcquire(sessionId);
            if (run != null) {
                try {
                    appendMessage(sessionId, ChatMessage.assistant(text));
                    return true;
                } finally {
                    run.close();
                }
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        LOG.info("后台诊断通知跳过：会话仍在运行 session={}", sessionId);
        return false;
    }

    /**
     * 从已有诊断记录格式化显示文本
     */
    private String formatDiagnosisResultFromMap(String code, Map<String, Object> diag) {
        // 单一口径 = DiagnosisSummaryFormatter（chat 侧只追加重新诊断提示）
        return com.jujin.harness.diagnosis.store.DiagnosisSummaryFormatter.format(diag, 200)
            + "\n💡 如需重新诊断请回复：重新诊断 " + code;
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
     * chat 历史轮次组装（chat-demo {@code toRequestMessages} 对标）：只保留
     * 「提问 + 有回答」成对轮次——失败/空轮不进上下文（错误文案不当上下文喂回去）；
     * 本轮 user 及其后不进（本轮由调用方单独传）。旧→新序。
     *
     * <p>分层由 {@link ChatHistoryPolicy} 决定：最近 N 轮 FULL（工具结果全文可用时）、
     * 之后 DIGEST（摘要）、更早 FINAL（只留正文）；总预算仍受 8K 字符约束。
     */
    private java.util.List<Map<String, Object>> chatHistory(String sessionId) {
        recoverIncompleteRuns(sessionId);
        var detailLoader = blockStore != null
            ? (java.util.function.Function<String, String>) ref -> blockStore.load(sessionId, ref)
            : null;
        return ChatHistoryBuilder.build(chatMemory.getMessages(sessionId), historyPolicy,
            replayPolicy, detailLoader);
    }


    /**
     * 一般对话 — 接 LLM 工具循环（概念模型第二个显式 Agent）。
     * 消息里出现 6 位代码时注入 code 绑定，资金流等个股工具才进面。
     */
    private ChatResponse handleGeneralChat(String sessionId, String message, ChatListener listener,
                                           java.util.List<ChatAttachments.Attachment> attachments,
                                           int docBudget) {
        toolRuntime.resetRun();
        var run = new java.util.LinkedHashMap<String, Object>();
        run.put("market", Market.CN);
        run.put("sessionId", sessionId);
        String code = extractCode(message);
        if (code != null) run.put("code", code);

        // 有 code 时建 DataFetchSnapshot 供工具面内数据读取复用；
        // refresh_data 属运维长尾（不在对话面，tool_invoke 也不会执行需审批的写操作）
        if (code != null && localDataStore != null) {
            try { run.put("session", localDataStore.newSession(code, Market.CN, null)); }
            catch (Exception e) { LOG.debug("DataFetchSnapshot 建立失败（忽略）: {}", e.getMessage()); }
        }

        // 账户上下文必须在解析工具面之前绑定：PortfolioAbility/BriefAbility 在
        // tools(run) 时读取 account，晚绑定会让工具仍走 default。
        String userId = chatMemory.userIdOf(sessionId);
        if (userId == null || userId.isBlank()) userId = DEFAULT_USER_ID;
        String account = effectiveAccount(userId);
        run.put("account", account);
        run.put("userId", userId);

        ToolFace face = abilities.resolve(SPEC, Ability.Bindings.of(run));
        if (face.tools().isEmpty()) {
            return ChatResponse.text("您好！我是智能选股助手，可以帮您：\n" +
                "1. 诊断股票 - 输入股票代码\n" +
                "2. 设置画像 - 说\"帮我设置投资画像\"\n" +
                "3. 获取推荐 - 说\"推荐股票\"");
        }

        try {
            // userId/account 已在解析工具面前绑定；此处只做记忆注入。
            // 记忆上下文（前缀稳定纪律，cindy 三层装配 context 层）：会话首注入时
            // 快照（只含账户级策展索引），此后整个会话复用——system 前缀不再随轮漂移；
            // query 相关召回走 memory_search 工具按需取（工具面内）。
            // 段序声明化：记忆段 order 90 恒在末尾（动态内容后置）
            String memCtx = memorySnapshotCtx(sessionId, account);
            String dataHint = DataIntent.systemHint(message);
            String batchHint = BatchIntent.systemHint(message);
            String watchlistHint = WatchlistIntent.systemHint(message);
            var preamble = com.jujin.harness.agent.prompt.PromptSections.assemble(chatPrompt(),
                new com.jujin.harness.agent.prompt.PromptSections.Section("data-intent", 80, dataHint),
                new com.jujin.harness.agent.prompt.PromptSections.Section("batch-intent", 81, batchHint),
                new com.jujin.harness.agent.prompt.PromptSections.Section("watchlist-intent", 82, watchlistHint),
                new com.jujin.harness.agent.prompt.PromptSections.Section("goal", 85, goalContext(sessionId)),
                new com.jujin.harness.agent.prompt.PromptSections.Section("memory", 90,
                    memCtx.isBlank() ? null
                        : "## 长期记忆（自动注入，可直接引用）\n" + memCtx));

            // ── 附件上下文构建（chat-demo 附件场景）：文档抽文本进 text part，
            //    图片转 data URL 进 image_url part（OpenAI 兼容形状，网关透传）──
            String docBlock = "";
            java.util.List<ChatAttachments.Attachment> images = attachments.stream()
                .filter(a -> "image".equals(a.kind())).limit(ChatAttachments.MAX_IMAGES).toList();
            var docs = attachments.stream()
                .filter(a -> !"image".equals(a.kind())).toList();
            for (var a : docs) {
                String extracted = ChatAttachments.extractText(a, docBudget);
                docBlock += extracted + "\n\n";
                // 文档附件进入片段级 RAG：始终用全文抽取（最多 100 万字符），
                // 不在每轮重复抽——首次入索引后按 attachmentId 跳过。
                if (!documentChunks.hasAttachment(userId, a.id())) {
                    String full = ChatAttachments.extractText(a, 1_000_000);
                    if (!full.startsWith("【附件") || !full.contains("暂不支持")) {
                        try {
                            documentChunks.indexAttachment(userId, sessionId, a.id(), a.name(), full);
                        } catch (Exception e) {
                            LOG.debug("附件入知识库失败（不阻断对话）: {}", e.getMessage());
                        }
                    }
                }
            }
            // 日期快照（latest_reminder 语义对标）：跨日首轮才注入，同日不重复
            String today = com.jujin.harness.market.TimeUtils.nowCn().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE)
                + " " + com.jujin.harness.market.TimeUtils.nowCn().getDayOfWeek().getDisplayName(
                    java.time.format.TextStyle.FULL, java.util.Locale.CHINESE);
            boolean reminderChanged = !today.equals(chatMemory.currentReminder(sessionId));
            String reminderPrefix = reminderChanged ? "【今天：" + today + "】\n" : "";
            if (reminderChanged) chatMemory.noteReminder(sessionId, today);

            String textPart = reminderPrefix + message
                + (docBlock.isBlank() ? "" : "\n\n【附件内容】\n" + docBlock.strip());
            Object userTurn = textPart;
            if (!images.isEmpty()) {
                var parts = new java.util.ArrayList<java.util.Map<String, Object>>();
                parts.add(java.util.Map.of("type", "text", "text", textPart));
                for (var img : images) {
                    try {
                        parts.add(java.util.Map.of("type", "image_url",
                            "image_url", java.util.Map.of("url", ChatAttachments.imageDataUrl(img))));
                    } catch (Exception e) {
                        LOG.warn("附件图片编码失败 {}: {}", img.name(), e.getMessage());
                    }
                }
                userTurn = parts;
            }

            var opts = new com.jujin.harness.agent.runner.AgentRunner.Options(preamble, null, true,
                listener == null ? null : use -> {
                    try { listener.onToolUse(use); } catch (Exception ignored) { }
                },
                listener == null ? null : delta -> {
                    try { listener.onDelta(delta); } catch (Exception ignored) { }
                },
                "chat").withToolDirectory()
                .withApprovalScope(approvalScope(sessionId))
                .withCancellation(this::isCancelled)
                .withSteerSource(this::drainSteers);
            var history = chatHistory(sessionId);
            var active = coordinator.current();
            if (active != null) active.markSteerable();
            com.jujin.harness.agent.runner.AgentRunner.RunReport report;
            try {
                report = chatRunner().run(SPEC, Ability.Bindings.of(run), userTurn, history, opts);
            } catch (java.io.IOException e) {
                if (isCancelled()) return ChatResponse.text("已停止本次回答。");
                if (images.isEmpty()) throw e;
                // 去图降级重试一次（模型可能不支持视觉输入）——代码层确定性兜底
                LOG.warn("含图请求失败（{}）— 去图重试一次", e.getMessage());
                String fallback = message + "\n\n（附件图片未能解析——当前模型可能不支持视觉输入，"
                    + "请用户以文字转述图片内容）";
                report = chatRunner().run(SPEC, Ability.Bindings.of(run), fallback, history, opts);
            }
            if (listener != null && report.usage() != null) {
                try { listener.onUsage(report.usage()); } catch (Exception ignored) { }
            }
            return chatReply(report, "", sessionId);
        } catch (com.jujin.harness.agent.runner.AgentRunner.Suspended e) {
            // HITL 挂起（语义已上收 AgentRunner）— 存本批恢复态，返回审批卡片
            var pending = storePending(sessionId, e, run);
            LOG.info("Chat suspended pending approval: {} card(s), batch {} (session {})",
                pending.calls().size(), pending.batchId(), sessionId);
            return approvalResponse(pending);
        } catch (IOException | InterruptedException e) {
            if (isCancelled()) return ChatResponse.text("已停止本次回答。");
            LOG.error("General chat failed: {}", e.getMessage());
            return ChatResponse.text("抱歉，这次没能好好回答您（" + e.getMessage() + "）。"
                + "您可以输入股票代码进行诊断，或说\"帮我设置投资画像\"。");
        }
    }

    /**
     * chat 自由循环的轮数预算。
     *
     * <p>2026-11-21 实机：maxTurns=3 对多步研究型提问太紧——模型连做 scan/quote/indicator/
     * flow/news 后发起 run_diagnosis（异步返回 running），预算已耗尽，连"查一下结果"的
     * get_latest_diagnosis 都发不出去，只能回答"预算已尽"。
     *
     * <p>2026-11-22 上调到 8（用户决定给足可能性）：6 只覆盖"查行情→查事件→诊断→查结果"
     * 这条理想链路，一旦诊断需要重跑、或多查一次板块/新闻，第 7、8 轮就没了。深度工作仍应
     * 交给 run_diagnosis（它有 10 轮 / 10 分钟自己的预算）——这里放宽的是**对话内的容错**，
     * 不是让它替代诊断。
     *
     * <p>代价：每轮都要重发完整 prompt（有 cache 但输入 token 仍按量计），8 轮比 6 轮多两次
     * 传输；被 15 分钟墙钟与 {@link AgentRunner.RunBudget#maxChars()} 两道兜底夹住。
     * maxChars 维持 30 万（超 60% 触发压缩），未改。
     */
    static final int CHAT_MAX_TURNS = 8;

    /** chat 单次 run（含审批续跑）的墙钟预算。 */
    static final long CHAT_DEADLINE_MS = 15 * 60_000L;
    /** chat 历史体量预算（首跑与续跑共用）。 */
    static final int CHAT_MAX_CHARS = 300_000;
    /** 只读子代理：轮次 / 历史体量 / 墙钟预算（docs/subagent.md）。 */
    static final int SUBAGENT_MAX_TURNS = 4;
    static final int SUBAGENT_MAX_CHARS = 120_000;
    static final long SUBAGENT_DEADLINE_MS = 180_000L;
    /** 父线程等待子代理的上限（与 task 工具 timeout 同档）。 */
    static final long SUBAGENT_JOIN_MS = 200_000L;
    /** 对话升级到正式 DAG 时使用的投资风格（与 streamUrl 共用，避免两处漂移）。 */
    static final String DEEP_DIAGNOSIS_STYLE = "momentum";
    /** 超时后续跑给最终收尾的最小窗口（不再用 1ms 的假窗口）。 */
    static final long CHAT_RESUME_MIN_DEADLINE_MS = 30_000L;

    /** chat 的自由循环执行器 — 预算 {@link #CHAT_MAX_TURNS} 轮、复核关（快进快出）、可挂起。
     *  墙钟 deadline 15 分钟（2026-11-22 随轮数一起放宽）：审计 2026-11-18 P1-4 引入 wall-clock
     *  兜底的初衷不变——防流式 LLM 挂死时请求无限悬置并占住并发闸门；15 分钟要装得下
     *  "诊断异步跑数分钟 + 两次查结果"这种真实链路。
     *  最后一轮由 runner 注入收尾指令并给空工具面，强制提前收敛。 */
    private com.jujin.harness.agent.runner.AgentRunner chatRunner() {
        return chatRunner(new com.jujin.harness.agent.runner.AgentRunner.RunBudget(
            CHAT_MAX_TURNS, CHAT_MAX_CHARS, CHAT_DEADLINE_MS));
    }

    private com.jujin.harness.agent.runner.AgentRunner chatRunner(
            com.jujin.harness.agent.runner.AgentRunner.RunBudget budget) {
        return new com.jujin.harness.agent.runner.AgentRunner(
            new com.jujin.harness.diagnosis.runner.LlmTurnChat(chatLlm),
            toolRuntime, abilities,
            new com.jujin.harness.agent.runner.ReviewGate(
                (v, ev, sp) -> com.jujin.harness.agent.runner.ReviewPolicy.Review.fp()),
            budget, true);
    }

    /**
     * 只读子代理：虚拟线程里跑一次独立 AgentRunner（4 轮 / 18 万字符 / 3 分钟）。
     *
     * <p>不传父历史、不写会话历史/journal；工具面只选只读能力，且
     * {@code ApprovalScope(READONLY)} 兜底拒绝写操作。父 run 的取消信号透传；
     * 子线程有独立的 ToolRuntime ThreadLocal，不污染父线程守卫状态。
     */
    public SubagentResult runSubagent(String prompt, String sessionId, String accountId) {
        // 本方法由 ToolRuntime 的 tool-* worker 调用，current() 是父 chat 线程的
        // ThreadLocal，取不到；按 session 查同一 coordinator 的活跃父 run。
        return runSubagentInternal(prompt, sessionId, accountId,
            coordinator.active(sessionId));
    }

    /**
     * 异步子代理任务（C5）：不绑定父 chat run 的取消信号——父轮次/父 run 结束或被停止
     * 都不影响已经 task_start 的任务；停止只走 task_stop。
     */
    public SubagentResult runSubagentDetached(String prompt, String sessionId,
                                              String accountId) {
        return runSubagentInternal(prompt, sessionId, accountId, null);
    }

    private SubagentResult runSubagentInternal(String prompt, String sessionId,
                                               String accountId,
                                               ChatSessionRuns.ActiveRun parent) {
        if (prompt == null || prompt.isBlank()) return SubagentResult.failure("任务不能为空");
        if (sessionId == null || sessionId.isBlank()) return SubagentResult.failure("缺少会话上下文");

        String userId = chatMemory.userIdOf(sessionId);
        if (userId == null || userId.isBlank()) userId = DEFAULT_USER_ID;
        String account = accountId == null || accountId.isBlank()
            ? SessionConsolidator.accountOf(userId) : accountId;

        var run = new java.util.LinkedHashMap<String, Object>();
        run.put("market", Market.CN);
        run.put("sessionId", sessionId);
        run.put("userId", userId);
        run.put("account", account);
        String code = extractCode(prompt);
        if (code != null) run.put("code", code);
        var bindings = Ability.Bindings.of(run);

        var opts = new com.jujin.harness.agent.runner.AgentRunner.Options(
            SubagentProfile.PREAMBLE, null, false, null, null, "subagent")
            .withApprovalScope(new ApprovalScope(ApprovalMode.READONLY))
            .withCancellation(() -> parent != null && parent.cancelled());

        var holder = new java.util.concurrent.atomic.AtomicReference<SubagentResult>();
        Thread worker = Thread.ofVirtual().name("subagent-" + sessionId).unstarted(() -> {
            try {
                if (toolRuntime != null) toolRuntime.setSessionId(sessionId);
                toolRuntime.resetRun();   // 子线程独立 ThreadLocal：不继承父 run 的守卫状态
                var report = chatRunner(new com.jujin.harness.agent.runner.AgentRunner.RunBudget(
                    SUBAGENT_MAX_TURNS, SUBAGENT_MAX_CHARS, SUBAGENT_DEADLINE_MS))
                    .run(SubagentProfile.SPEC, bindings, prompt, opts);
                holder.set(toSubagentResult(report));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                holder.set(SubagentResult.cancelled("已取消"));
            } catch (Throwable t) {
                holder.set(SubagentResult.failure("子代理运行失败："
                    + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage())));
            } finally {
                if (toolRuntime != null) toolRuntime.clearSessionId();
                Thread.interrupted();   // 清中断位（虚拟线程即弃）
            }
        });
        worker.start();
        try {
            worker.join(SUBAGENT_JOIN_MS);
        } catch (InterruptedException e) {
            worker.interrupt();
            Thread.currentThread().interrupt();
            return SubagentResult.cancelled("已取消");
        }
        if (worker.isAlive()) {
            worker.interrupt();
            return SubagentResult.timeout("子代理超时（> " + (SUBAGENT_JOIN_MS / 1000) + " 秒）");
        }
        var result = holder.get();
        return result != null ? result : SubagentResult.failure("子代理没有返回结果");
    }

    /** AgentRunner 报告 → 子代理结果（取消原样保留，无结论记失败）。 */
    private static SubagentResult toSubagentResult(
            com.jujin.harness.agent.runner.AgentRunner.RunReport r) {
        if (r.reason() == com.jujin.harness.agent.runner.AgentRunner.StopReason.CANCELLED) {
            return SubagentResult.cancelled("已取消");
        }
        if (r.answer() == null) {
            return SubagentResult.failure("子代理未给出结论（" + r.reason() + "）");
        }
        return SubagentResult.success(r.answer(), r.turns(), r.toolsUsed());
    }

    /** 链式挂起：把本段消耗累加到上一段，保住单次 run 的预算不变量。 */
    static com.jujin.harness.agent.runner.AgentRunner.Suspended accumulateSuspension(
            com.jujin.harness.agent.runner.AgentRunner.Suspended previous,
            com.jujin.harness.agent.runner.AgentRunner.Suspended next) {
        return com.jujin.harness.agent.runner.AgentRunner.Suspended.restore(
            next.messages, next.batch, next.pendingApprovals, next.scratchpad,
            next.toolsUsed, next.toolTrace, next.gaveUp,
            previous.turn + next.turn, previous.elapsedMs + next.elapsedMs);
    }

    /** 挂起后续跑预算：已用轮次/墙钟不重置；旧快照 0 值按全预算处理。 */
    static com.jujin.harness.agent.runner.AgentRunner.RunBudget resumeBudget(
            com.jujin.harness.agent.runner.AgentRunner.Suspended suspended) {
        int remainingTurns = Math.max(1, CHAT_MAX_TURNS - Math.max(0, suspended.turn));
        long remainingDeadline = Math.max(CHAT_RESUME_MIN_DEADLINE_MS,
            CHAT_DEADLINE_MS - Math.max(0L, suspended.elapsedMs));
        return new com.jujin.harness.agent.runner.AgentRunner.RunBudget(
            remainingTurns, CHAT_MAX_CHARS, remainingDeadline);
    }

    /** 只有 web 工具**实际成功**过才允许写“已联网核验”；失败/空结果不算。 */
    static boolean hasSuccessfulWebTool(
            java.util.List<com.jujin.harness.agent.runner.AgentRunner.ToolUse> trace) {
        return trace != null && trace.stream().anyMatch(t ->
            t.tool() != null && t.tool().startsWith("web_")
                && t.status() == com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK);
    }

    /** 无最终答案时按终止原因给不同文案；收尾超时不能复用通用道歉语。 */
    static String nullAnswerText(com.jujin.harness.agent.runner.AgentRunner.StopReason reason) {
        if (reason == com.jujin.harness.agent.runner.AgentRunner.StopReason.WRAPUP_TIMEOUT) {
            return "本次运行超出时长上限，已停止回答。已执行的工具结果可能仍保留在本轮执行记录中；"
                + "可以缩小问题范围后重试。";
        }
        if (reason == com.jujin.harness.agent.runner.AgentRunner.StopReason.HARD_ABORT) {
            return "检测到工具调用异常循环，已中止本次回答。请换个问法，或直接输入股票代码进行诊断。";
        }
        return "抱歉，这次没能好好回答您。"
            + "您可以输入股票代码进行诊断，或说\"帮我设置投资画像\"。";
    }

    /** 循环结果 → 用户回复（按 StopReason 分支 + 联网核验标注 + 回答提取保持旧行为）。 */
    private ChatResponse chatReply(com.jujin.harness.agent.runner.AgentRunner.RunReport r,
                                   String prefix, String sessionId) {
        if (r.reason() == com.jujin.harness.agent.runner.AgentRunner.StopReason.CANCELLED) {
            return ChatResponse.text("已停止本次回答。");
        }
        if (r.answer() == null) {
            if (r.reason() == com.jujin.harness.agent.runner.AgentRunner.StopReason.HARD_ABORT) {
                LOG.warn("Chat tool loop aborted by guard");
            }
            String text = prefix + nullAnswerText(r.reason());
            if (!r.toolTrace().isEmpty()) {
                return new ChatResponse.ToolTraceResponse(text, sessionId, r.toolTrace(),
                    buildAssistantBlocks(r, text, sessionId));
            }
            return ChatResponse.text(text);
        }
        String reply = extractReplyText(r.answer());
        if (hasSuccessfulWebTool(r.toolTrace())) {
            reply += "\n\n\ud83d\udd0d 以上信息已经联网核验。";
        }
        // ── 块序列（block delta）：把本轮工具轨迹织进 assistant 消息，
        //    下一轮追问时模型能看到"上轮查过什么、结果是什么"（不必重查）。
        //    工具结果全文存 sidecar（ChatBlockStore），回放只带摘要。
        if (!r.toolTrace().isEmpty()) {
            // 块序列随响应带回（ChatResponse 承载），chat() 落历史时消费
            return new ChatResponse.ToolTraceResponse(prefix + reply, sessionId, r.toolTrace(),
                buildAssistantBlocks(r, prefix + reply, sessionId));
        }
        if (!reply.isBlank())
            return new ChatResponse.ToolTraceResponse(prefix + reply, sessionId, List.of(),
                List.of(new MessageBlock.Text(reply)));
        return ChatResponse.text(prefix + reply);
    }

    /** 本轮 assistant 的块序列（工具调用/结果 + 正文）。detail 全文落 sidecar。 */
    private java.util.List<MessageBlock> buildAssistantBlocks(
            com.jujin.harness.agent.runner.AgentRunner.RunReport r, String reply, String sessionId) {
        var blocks = new java.util.ArrayList<MessageBlock>();
        for (var use : r.toolTrace()) {
            String callId = "call_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            blocks.add(new MessageBlock.ToolUse(callId, use.tool(), use.argsSummary()));
            String detail = use.fullResult() != null ? use.fullResult() : use.resultSummary();
            String detailRef = blockStore != null && sessionId != null
                ? blockStore.save(sessionId, use.tool(), detail) : null;
            blocks.add(new MessageBlock.ToolResult(callId, use.tool(), use.resultSummary(), detailRef));
        }
        if (reply != null && !reply.isBlank()) blocks.add(new MessageBlock.Text(reply));
        return blocks;
    }


    /**
     * 把最终助手回复写入会话历史：有块序列写块，否则纯文本。
     * 审批卡（APPROVAL_REQUEST）不落历史——它是可重建的运行态，不是对话内容。
     */
    private void rememberAssistant(String sessionId, ChatResponse response) {
        if (sessionId == null || response == null
            || response instanceof ChatResponse.ApprovalResponse) {
            if (response instanceof ChatResponse.ApprovalResponse) {
                var current = coordinator.current();
                if (current != null) current.markSuspended();
            }
            return;
        }
        var blocks = blocksOf(response);
        if (!blocks.isEmpty()) {
            appendMessage(sessionId, ChatMessage.assistantOf(blocks));
        } else if (response.text() != null) {
            appendMessage(sessionId, ChatMessage.assistant(response.text()));
        }
    }

    /** 追加消息；滚动窗口淘汰旧消息时同步清理其工具结果 sidecar。 */
    private void appendMessage(String sessionId, ChatMessage message) {
        var result = chatMemory.addMessageWithResult(sessionId, message, false);
        var active = coordinator.current();
        if (active != null) active.setLastAppendPersisted(result.persisted());
        if (result.persisted()) {
            cleanupSidecars(blockStore, sessionId, result.evicted());
            journals.seal(sessionId);
        }
    }

    /** 恢复消息专用：先确认落盘，失败时由 store 回滚内存，成功后才清理被淘汰 sidecar。 */
    private boolean appendRecoveredMessage(String sessionId, ChatMessage message) {
        var result = chatMemory.addMessageWithResult(sessionId, message);
        var active = coordinator.current();
        if (active != null) active.setLastAppendPersisted(result.persisted());
        if (result.persisted()) cleanupSidecars(blockStore, sessionId, result.evicted());
        return result.persisted();
    }

    /** 删除一条消息里所有工具结果全文 sidecar（截断/滚动淘汰）。 */
    static void cleanupSidecars(ChatBlockStore blockStore, String sessionId, ChatMessage message) {
        if (blockStore == null || message == null) return;
        for (var block : message.blocks()) {
            if (block instanceof MessageBlock.ToolResult result
                && result.detailRef() != null) {
                blockStore.delete(sessionId, result.detailRef());
            }
        }
    }

    /** 响应里携带的块序列（仅 ToolTraceResponse 有；其余为空）。 */
    private static java.util.List<MessageBlock> blocksOf(ChatResponse r) {
        return r instanceof ChatResponse.ToolTraceResponse t ? t.blocks() : java.util.List.of();
    }

    /** 最终回答提取——模型若把回答包成 JSON（reply/最长字符串字段），保持旧提取行为。 */
    private static String extractReplyText(String answer) {
        if (answer == null) return null;
        String a = answer.strip();
        if (a.startsWith("{")) {
            try {
                var t = com.jujin.freeway.commons.json.JsonUtils.parseObject(a);
                if (t != null && !t.isEmpty() && t.get("choices") == null) return extractReply(t);
            } catch (Exception ignored) {
                // 非法 JSON 回答原样给用户（与旧 parseJsonSafely 同形）
            }
        }
        return answer;
    }

    /**
     * HITL 恢复 — 批准/拒绝后从挂起点续跑。
     *
     * <p>批准：用预决策 ALLOW 经 ToolRuntime 执行**原 tool_call**（复用原 call id，
     * 防决策失配——assessment 防御细节 #1），在其后追加 tool 消息并续跑循环。
     * 拒绝：tool 结果 = 拒绝文本，LLM 据此继续回答。
     *
     * @return 续跑的最终回复；挂起单不存在/过期返回 null（调用方 404）
     */
    /** 该用户的会话列表（HTTP /api/chat/history 面）— 内存 + 磁盘双源。 */
    public java.util.List<ChatSessionStore.SessionInfo> sessions(String userId) {
        return sessions(userId, ChatSessionStore.DEFAULT_ACCOUNT);
    }

    public java.util.List<ChatSessionStore.SessionInfo> sessions(String userId, String accountId) {
        return chatMemory.getUserSessions(userId, accountId);
    }

    /** 该用户当前活动会话 id（未建会话返回 null）。 */
    public String currentSession(String userId) {
        return currentSession(userId, ChatSessionStore.DEFAULT_ACCOUNT);
    }

    public String currentSession(String userId, String accountId) {
        return chatMemory.currentSessionId(userId, accountId);
    }

    /** 一个会话的原始消息流（内存 + 磁盘双源；/api/chat/history?sessionId= 恢复面）。 */
    public java.util.List<ChatMessage> messages(String sessionId) {
        recoverIncompleteRuns(sessionId);
        var messages = chatMemory.getMessages(sessionId);
        reconcileSidecars(sessionId);
        return messages;
    }

    /** D9：会话空闲时对账 sidecar（读路径 + run 收尾都触发，孤儿不再长期积累）。 */
    private void reconcileSidecars(String sessionId) {
        if (blockStore == null || sessionId == null || sessionId.isBlank()) return;
        if (!sidecarReconciling.add(sessionId)) return;
        try {
            coordinator.ifIdle(sessionId, () ->
                blockStore.reconcile(sessionId, chatMemory.getMessages(sessionId)));
        } finally {
            sidecarReconciling.remove(sessionId);
        }
    }

    /**
     * 恢复上次崩溃遗留的未收尾运行：把旁路日志里的增量/工具摘要追加为一条
     * 带「⚠️ 上次运行中断」标记的助手消息；运行中不扫描，避免误伤当前 run。
     */
    private void recoverIncompleteRuns(String sessionId) {
        if (sessionsDir == null || sessionId == null || sessionId.isBlank()) return;
        // D7：active 检查与 journal 扫描在同一临界区，防止新 run 刚创建 journal 被当成上次中断。
        coordinator.ifIdle(sessionId, () ->
            journals.recover(sessionId, r -> {
                String head = "⚠️ 上次运行在生成中中断"
                    + (r.startedAt().isBlank() ? "" : "（开始于 " + r.startedAt() + "）")
                    + "。以下为已生成的部分内容：\n\n";
                String tools = r.tools().isEmpty() ? ""
                    : "\n\n工具轨迹：\n- " + String.join("\n- ", r.tools());
                return appendRecoveredMessage(sessionId,
                    ChatMessage.assistant(head + r.text() + tools));
            }));
    }

    /** 显式新建会话并切为当前（多会话切换器）。 */
    public String createSession(String userId) {
        return createSession(userId, ChatSessionStore.DEFAULT_ACCOUNT);
    }

    public String createSession(String userId, String accountId) {
        String sessionId = chatMemory.createSession(userId, accountId);
        if (programInbox != null) programInbox.openSession(sessionId);
        return sessionId;
    }

    /** 切换当前会话（多会话切换器）；null = 不存在或归属不符。 */
    public String useSession(String userId, String sessionId) {
        return useSession(userId, ChatSessionStore.DEFAULT_ACCOUNT, sessionId);
    }

    public String useSession(String userId, String accountId, String sessionId) {
        return chatMemory.useSession(userId, accountId, sessionId);
    }

    /** 会话改名（空 title = 清除自定义标题回落到 preview）。 */
    public boolean renameSession(String userId, String sessionId, String title) {
        return chatMemory.rename(userId, sessionId, title);
    }

    /** 会话归属账户（缺失/旧会话 null）。 */
    public String sessionAccount(String sessionId) {
        return chatMemory.sessionAccount(sessionId);
    }

    /** 测试/同包流程：journal 生命周期服务（含 abandon 登记）。 */
    ChatJournalService journals() { return journals; }

    /** 测试用：运行控制协调器（不改公开 API）。 */
    ChatRunCoordinator coordinator() { return coordinator; }

    /** 会话归属用户（缺失/未知 null）；删除/改名前的归属校验用。 */
    public String sessionOwner(String sessionId) {
        return chatMemory.userIdOf(sessionId);
    }

    /** 从 index 起截断会话消息流（消息编辑重发的服务端同断）。 */
    public int truncateMessages(String sessionId, int index) {
        return truncateMessagesWithResult(sessionId, index).removed();
    }

    /** 截断并返回是否真正落盘，供 HTTP 层向客户端暴露。 */
    public TruncateOutcome truncateMessagesWithResult(String sessionId, int index) {
        if (sessionId == null || sessionId.isBlank()) return new TruncateOutcome(0, true);
        var run = coordinator.tryAcquire(sessionId);
        if (run == null) throw new SessionBusyException(status(sessionId));
        try {
            if (!approvals.pending(sessionId).isEmpty()) {
                throw new SessionBusyException(status(sessionId));
            }
            var truncated = chatMemory.truncateFromWithResult(sessionId, index);
            if (truncated.persisted()) {
                for (var message : truncated.removed()) cleanupSidecars(blockStore, sessionId, message);
                if (!truncated.removed().isEmpty()) journals.seal(sessionId);
            }
            return new TruncateOutcome(truncated.removed().size(), truncated.persisted());
        } finally {
            run.close();
        }
    }

    /** 截断结果：移除条数 + 主消息文件是否落盘。 */
    public record TruncateOutcome(int removed, boolean persisted) {}

    /** 重新生成前被移除的最后一条 user 内容（附件 id 供客户端原样重发）。 */
    public record Regenerated(String message, java.util.List<String> attachmentIds,
                              boolean persisted) {}

    public Regenerated truncateForRegenerate(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        if (chatMemory.userIdOf(sessionId) == null) return null;
        var run = coordinator.tryAcquire(sessionId);
        if (run == null) throw new SessionBusyException(status(sessionId));
        try {
            if (!approvals.pending(sessionId).isEmpty()) {
                throw new SessionBusyException(status(sessionId));
            }
            var messages = chatMemory.getMessages(sessionId);
            int userIdx = -1;
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i).role() == ChatMessage.Role.USER) {
                    userIdx = i;
                    break;
                }
            }
            if (userIdx < 0) return null;
            String prompt = messages.get(userIdx).content();
            if (prompt == null || prompt.isBlank()) return null;
            // 历史里的 user 消息带 📎 名称行；重发时附件内容由 attachmentIds 注入，
            // 不能把名称行当正文再发一次。
            int attachLine = prompt.lastIndexOf("\n\n📎 ");
            if (attachLine >= 0) prompt = prompt.substring(0, attachLine);
            var attachments = chatMemory.recentAttachments(sessionId);
            var truncated = chatMemory.truncateFromWithResult(sessionId, userIdx);
            if (truncated.persisted()) {
                for (var message : truncated.removed()) cleanupSidecars(blockStore, sessionId, message);
                if (!truncated.removed().isEmpty()) journals.seal(sessionId);
            }
            return new Regenerated(prompt, attachments, truncated.persisted());
        } finally {
            run.close();
        }
    }

    /**
     * 编辑重发：按 user 消息原文定位（最后一条匹配），不再依赖客户端渲染索引。
     * 历史 API 可能过滤问候/空消息，客户端 index 与服务端消息流并无稳定对应关系。
     *
     * @return false = 没有匹配的 user 消息
     */
    public boolean truncateForEdit(String sessionId, String content) {
        return truncateForEdit(sessionId, content, null);
    }

    public boolean truncateForEdit(String sessionId, String content, Integer hintIndex) {
        return truncateForEditWithResult(sessionId, content, hintIndex).truncated();
    }

    /** 编辑截断结果：是否命中消息 + 主消息文件是否落盘。 */
    public record EditOutcome(boolean truncated, boolean persisted) {}

    public EditOutcome truncateForEditWithResult(String sessionId, String content,
                                                 Integer hintIndex) {
        if (sessionId == null || sessionId.isBlank() || content == null || content.isBlank()) {
            return new EditOutcome(false, true);
        }
        if (chatMemory.userIdOf(sessionId) == null) return new EditOutcome(false, true);
        var run = coordinator.tryAcquire(sessionId);
        if (run == null) throw new SessionBusyException(status(sessionId));
        try {
            if (!approvals.pending(sessionId).isEmpty()) {
                throw new SessionBusyException(status(sessionId));
            }
            var messages = chatMemory.getMessages(sessionId);
            int userIdx = -1;
            // 客户端 index 只是 hint（本地问候/空消息会让绝对下标漂移）；
            // 只有它确实指向同内容 USER 时才采用，否则回落到最后一条匹配。
            if (hintIndex != null && hintIndex >= 0 && hintIndex < messages.size()) {
                var hinted = messages.get(hintIndex);
                if (hinted.role() == ChatMessage.Role.USER && content.equals(hinted.content())) {
                    userIdx = hintIndex;
                }
            }
            if (userIdx < 0) {
                for (int i = messages.size() - 1; i >= 0; i--) {
                    var m = messages.get(i);
                    if (m.role() == ChatMessage.Role.USER && content.equals(m.content())) {
                        userIdx = i;
                        break;
                    }
                }
            }
            if (userIdx < 0) return new EditOutcome(false, true);
            var truncated = chatMemory.truncateFromWithResult(sessionId, userIdx);
            if (truncated.persisted()) {
                for (var message : truncated.removed()) cleanupSidecars(blockStore, sessionId, message);
                if (!truncated.removed().isEmpty()) journals.seal(sessionId);
            }
            return new EditOutcome(true, truncated.persisted());
        } finally {
            run.close();
        }
    }

    /** chat 附件面（存储 + 抽取；sessions/attachments/ 与会话落盘同根）。 */
    public ChatAttachments attachments() {
        return attachments;
    }

    /** 清空一个会话（内存 + 磁盘）。 */
    public void clearSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        // 先占住会话：防止「status 看到空闲 → 另一个 chat 抢进来 → 这里把会话删了」的竞态。
        var run = coordinator.tryAcquire(sessionId);
        if (run == null) {
            throw new SessionBusyException(status(sessionId));
        }
        try {
            var pending = approvals.pending(sessionId);
            if (!pending.isEmpty()) {
                int cards = pending.stream().mapToInt(x -> x.undecided().size()).sum();
                throw new SessionBusyException(new ChatSessionStatus(sessionId,
                    false, false, cards, 0, null, 0L, false, true, false));
            }
            approvals.removeSession(sessionId);
            // 会话收尾巩固（memory-design §3 M2 L1）：同步快照（删文件前最后机会）+ 异步提炼——
            // 同步 fast model 会拖住 DELETE 线程数分钟（审计 P1-3）
            try {
                consolidator.consolidateInBackground(sessionId);
            } catch (Exception e) {
                LOG.warn("Session consolidation dispatch failed: {}", e.getMessage());
            }
            coordinator.clearSessionQueue(sessionId);
            journals.clear(sessionId);
            goals.clear(sessionId);
            if (subagentTasks != null) subagentTasks.cancelSession(sessionId);
            if (toolRuntime != null) toolRuntime.clearSessionPermissions(sessionId);
            if (programInbox != null) {
                programInbox.closeSession(sessionId);   // 先关：执行中任务的迟到通知直接丢弃
                programInbox.clear(sessionId);
            }
            chatMemory.clearSession(sessionId);
            if (blockStore != null) blockStore.deleteSession(sessionId);   // 工具结果 sidecar
        } finally {
            run.close();
        }
    }

    /** 会话级审批上下文（模式 + 总是允许记忆）。 */
    public ApprovalScope approvalScope(String sessionId) {
        return approvals.scope(sessionId);
    }

    public ApprovalMode approvalMode(String sessionId) {
        return approvals.mode(sessionId);
    }

    /** 当前线程是否已收到停止请求（供 AgentRunner/工具循环检查）。 */
    private boolean isCancelled() {
        var run = coordinator.current();
        return run != null && run.cancelled();
    }

    /** 会话运行态（busy / pending HITL / 可删除性）。 */
    public ChatSessionStatus status(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return new ChatSessionStatus("", false, false, 0, 0, null, 0L, false, false, true);
        }
        var run = coordinator.status(sessionId);
        var pending = approvals.pending(sessionId);
        int pendingCards = pending.stream().mapToInt(p -> p.undecided().size()).sum();
        boolean occupied = run.busy() || !pending.isEmpty();
        return new ChatSessionStatus(sessionId, run.busy(), false, pendingCards,
            run.pendingSteers(), run.activeRunId(), run.startedAt(), run.cancelRequested(),
            occupied, !occupied);
    }

    /** 请求停止当前会话的 chat 运行与排队；返回 false = 两者都不存在。 */
    public boolean stop(String sessionId) {
        return coordinator.stop(sessionId);
    }

    /**
     * 运行中插话：把用户补充写进当前 run 的邮箱，下一个推理边界生效。
     *
     * <p>零持久化：插话不写入会话历史，也不触发新一轮 run；run 结束后邮箱清空。
     */
    public ChatRunCoordinator.SteerResult steer(String sessionId, String text) {
        return coordinator.steer(sessionId, text);
    }

    /** AgentRunner 在每轮开始取插话（运行线程调用，读当前线程的 run）。 */
    private java.util.List<String> drainSteers() {
        return coordinator.drainSteers();
    }

    /**
     * 运行中排队：受理一条消息，当前 run 结束后自动执行。
     *
     * <p>只在当前会话确实有活跃 run 时受理；排队结果写入会话历史，客户端轮询状态后刷新。
     */
    public ChatRunCoordinator.QueueResult enqueue(String userId, String message, String sessionId,
                                                  java.util.List<String> attachmentIds,
                                                  String accountId) {
        return coordinator.enqueue(userId, message, sessionId, attachmentIds, accountId);
    }

    /** 当前会话排队状态；无队列返回 null。 */
    public ChatRunCoordinator.QueueStatus queueStatus(String sessionId) {
        return coordinator.queueStatus(sessionId);
    }

    /** 取消会话排队（不影响当前 run）。 */
    public boolean cancelQueued(String sessionId) {
        return coordinator.cancelQueued(sessionId);
    }

    /** 清理已结束的队列状态；进行中的队列转为取消。 */
    public boolean clearQueue(String sessionId) {
        return coordinator.clearQueue(sessionId);
    }

    /** 当前 run 收尾后启动下一条排队消息（虚拟线程，不占 HTTP 线程）。 */
    private void maybeStartQueued(String sessionId) {
        // 还有未决审批时先不启动：等最后一张卡续跑完再触发，避免队列线程空转 15 分钟。
        if (!approvals.pending(sessionId).isEmpty()) return;
        var item = coordinator.claimQueued(sessionId);
        if (item == null) return;
        try {
            Thread.ofVirtual().name("chat-queue-" + item.queueId()).start(() -> runQueued(item));
        } catch (RuntimeException e) {
            coordinator.failQueued(item.queueId(), "queue_start_failed");
            LOG.warn("Chat queue start failed for {}: {}", item.queueId(), e.getMessage());
        }
    }

    private void runQueued(ChatRunCoordinator.QueuedMessage item) {
        try {
            for (int i = 0; i < 1800; i++) {   // 最多等 15 分钟（审批挂起等）
                if (coordinator.queueCancelled(item.queueId())) return;
                ChatResponse response = chat(item.userId(), item.message(), null,
                    item.sessionId(), item.attachmentIds(), item.accountId());
                if (!(response instanceof ChatResponse.BusyResponse)) {
                    coordinator.completeQueued(item.queueId());
                    return;
                }
                Thread.sleep(500);
            }
            coordinator.failQueued(item.queueId(), "queue_wait_timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            coordinator.failQueued(item.queueId(), "queue_interrupted");
        } catch (Exception e) {
            LOG.warn("Chat queue run failed for {}: {}", item.queueId(), e.getMessage());
            coordinator.failQueued(item.queueId(), "queue_failed");
        }
    }

    /** 会话运行态快照。 */
    public record ChatSessionStatus(String sessionId, boolean busy, boolean admitting,
                                    int pendingHitl, int queuedSteers, String activeRunId,
                                    long startedAt, boolean cancelRequested, boolean occupied,
                                    boolean removable) {}

    /** 会话占用（运行中或有未决审批）导致删除/清空被拒。 */
    public static final class SessionBusyException extends RuntimeException {
        public final ChatSessionStatus status;
        public SessionBusyException(ChatSessionStatus status) {
            super("会话正在处理中或存在未决审批: " + status.sessionId());
            this.status = status;
        }
    }

    public void setApprovalMode(String sessionId, ApprovalMode mode) {
        approvals.setMode(sessionId, mode);
    }

    /** 当前会话所有未决批次（TUI / 刷新页面后恢复审批卡）。 */
    public List<ChatHitlStore.Pending> pendingApprovals(String sessionId) {
        return approvals.pending(sessionId);
    }

    /**
     * 审批恢复（原子消费）。
     *
     * <p>逐张卡片提交决策；本批全部决策齐备时才真正续跑（零执行 → 全批执行）。
     *
     * @param sessionId 调用方所在会话；必须与挂起批次归属一致（防跨会话批准）
     */
    public ChatResponse resume(String toolCallId, String decision, String sessionId) {
        ApprovalDecision parsed;
        try {
            parsed = ApprovalDecision.parse(decision);
        } catch (IllegalArgumentException e) {
            return ChatResponse.text("未知审批动作：" + decision
                + "（可用 approve/allow、reject/deny、skip）");
        }
        return resume(toolCallId, parsed, sessionId);
    }

    /** 结构化决策入口（备注 / 记住 / 参数修正）——先占会话运行，再记录决策。 */
    public ChatResponse resume(String toolCallId, ApprovalDecision decision, String sessionId) {
        return resume(toolCallId, decision, sessionId, null);
    }

    /** 流式恢复入口：listener 只在本批最后一张卡真正续跑时收到增量。 */
    public ChatResponse resume(String toolCallId, ApprovalDecision decision, String sessionId,
                               ChatListener listener) {
        return resumeCoordinator.resume(toolCallId, decision, sessionId, listener);
    }

    /**
     * 审批续跑引擎（ChatResumeCoordinator 回调）：本批齐备且非降级时进入这里。
     *
     * <p>只做 AgentRunner.resume、工具/预算/链式挂起与错误映射；会话/审批/journal
     * 生命周期由 coordinator 负责，cards/duplicate/degraded 分支也在那边。
     */
    private ChatResponse resumeEngine(ChatHitlStore.Pending pend, ApprovalDecision decision,
                                      ChatListener listener) {
        if (toolRuntime != null) toolRuntime.setSessionId(pend.sessionId());
        try {
            return resumeEngineInner(pend, decision, listener);
        } finally {
            if (toolRuntime != null) toolRuntime.clearSessionId();
        }
    }

    private ChatResponse resumeEngineInner(ChatHitlStore.Pending pend, ApprovalDecision decision,
                                           ChatListener listener) {
        var scope = approvalScope(pend.sessionId());
        LOG.info("HITL batch complete: {} call(s), decisions={} (session {})",
            pend.calls().size(),
            pend.decisions().entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue().action()).toList(),
            pend.sessionId());
        toolRuntime.resetRun();   // resume 是新 run——ThreadLocal 守卫/aborted 不串（审计 P2-6）
        try {
            var suspension = pend.suspension();
            // 运行绑定只持久化了简单值；按 code 重建数据快照（旧快照不可跨进程复用）
            var liveRun = ChatRunState.restore(pend.run(), localDataStore);
            // 会话在挂起后可能被删除——userIdOf 返回 null 时落 default 账户；
            // system prompt 复用挂起时的 messages，不重建前缀。
            String resumeUser = chatMemory.userIdOf(pend.sessionId());
            if (resumeUser == null || resumeUser.isBlank()) resumeUser = DEFAULT_USER_ID;
            Object boundAccount = pend.run() != null ? pend.run().get("account") : null;
            String resumeAccount = boundAccount instanceof String a ? a : null;
            if (resumeAccount == null || resumeAccount.isBlank())
                resumeAccount = SessionConsolidator.accountOf(resumeUser);
            // 旧版本挂起态可能没有 userId/account 简单值：补回本次解析的归属，
            // 否则续跑工具会落到 default 账户。
            if (!(liveRun.get("userId") instanceof String u) || u.isBlank())
                liveRun.put("userId", resumeUser);
            if (!(liveRun.get("account") instanceof String a) || a.isBlank())
                liveRun.put("account", resumeAccount);
            // AgentRunner.resume 复用挂起时的 messages（含原 system prompt），
            // 不再重建 preamble——重建既不会进上下文，也会破坏前缀稳定。
            var opts = new com.jujin.harness.agent.runner.AgentRunner.Options(null, null,
                true,
                listener == null ? null : u -> {
                    try { listener.onToolUse(u); } catch (Exception ignored) { }
                },
                listener == null ? null : delta -> {
                    try { listener.onDelta(delta); } catch (Exception ignored) { }
                },
                "chat").withToolDirectory().withApprovalScope(scope)
                .withCancellation(this::isCancelled)
                .withSteerSource(this::drainSteers);
            var activeRun = coordinator.current();
            if (activeRun != null) activeRun.markSteerable();
            // 审批续跑沿用同一 run 的剩余预算：轮次从挂起点继续计，
            // 墙钟扣掉挂起前已经消耗的部分，避免每次审批都重置 8 轮 / 15 分钟。
            var report = chatRunner(resumeBudget(suspension))
                .resume(SPEC, Ability.Bindings.of(liveRun), opts,
                suspension, pend.decisions());
            if (listener != null && report.usage() != null) {
                try { listener.onUsage(report.usage()); } catch (Exception ignored) { }
            }
            boolean anyApproved = pend.decisions().values().stream()
                .anyMatch(ApprovalDecision::approved);
            String prefix = anyApproved
                ? "\ud83d\udcdd 已按你的批准执行。\n\n"
                : "\u23ed 已按你的决定跳过本次工具调用。\n\n";
            var resumed = chatReply(report, prefix, pend.sessionId());
            rememberAssistant(pend.sessionId(), resumed);
            return resumed;
        } catch (com.jujin.harness.agent.runner.AgentRunner.Suspended e2) {
            // 续跑中再次挂起 — 累加前一段预算后再登记新批次；
            // 否则链式审批会把每一段都当成新 run，轮次/墙钟被逐段重置。
            var accumulated = accumulateSuspension(pend.suspension(), e2);
            var next = storePending(pend.sessionId(), accumulated, pend.run());
            return approvalResponse(next);
        } catch (com.jujin.harness.agent.tool.ToolRuntime.CancelledException ex) {
            LOG.info("Chat resume cancelled: {}", ex.getMessage());
            var stopped = ChatResponse.text("已停止本次回答。");
            rememberAssistant(pend.sessionId(), stopped);
            return stopped;
        } catch (com.jujin.harness.agent.tool.ToolRuntime.AbortedException ex) {
            LOG.warn("Chat resume aborted by guard: {}", ex.getMessage());
            var aborted = ChatResponse.text("检测到工具调用异常循环，已中止本次回答。");
            rememberAssistant(pend.sessionId(), aborted);
            return aborted;
        } catch (IOException | InterruptedException | RuntimeException ex) {
            if (isCancelled()) {
                var stopped = ChatResponse.text("已停止本次回答。");
                rememberAssistant(pend.sessionId(), stopped);
                return stopped;
            }
            LOG.error("Chat resume failed: {}", ex.getMessage(), ex);
            var failed = ChatResponse.text("恢复对话时出错（" + ex.getMessage() + "）。");
            rememberAssistant(pend.sessionId(), failed);
            return failed;
        }
    }

    /** 把一次挂起登记为批次并落盘（元数据可恢复，suspension/run 仅内存）。 */
    private ChatHitlStore.Pending storePending(String sessionId,
            com.jujin.harness.agent.runner.AgentRunner.Suspended e, Map<String, Object> run) {
        return approvals.register(sessionId, e, run,
            chatMemory.userIdOf(sessionId), accountOfRun(run));
    }

    private static String accountOfRun(Map<String, Object> run) {
        return run != null && run.get("account") instanceof String a && !a.isBlank()
            ? a : null;
    }

    /** 批次 → 审批卡片响应（只展示仍待决策的卡；全部已决策时回退全量）。 */
    private ChatResponse approvalResponse(ChatHitlStore.Pending p) {
        var targets = p.undecided().isEmpty() ? p.calls() : p.undecided();
        String expiresAt0;
        try {
            expiresAt0 = java.time.Instant.parse(p.createdAt())
                .plusMillis(ChatHitlStore.TTL_MS).toString();
        } catch (Exception e) {
            expiresAt0 = null;
        }
        final String expiresAt = expiresAt0;
        var cards = targets.stream()
            .map(c -> new ApprovalCard(c.toolCallId(), c.toolName(), approvalTitle(c.toolName()),
                approvalSummary(c.toolArgsJson()), c.toolArgsJson(), c.reason(),
                c.alwaysAsk(), expiresAt))
            .toList();
        return ChatResponse.approvalRequest(p.sessionId(), p.batchId(), cards);
    }

    /** 工具的人类可读动作名（审批卡标题）；未列出的回退工具名。 */
    public static String approvalTitle(String tool) {
        return switch (tool) {
            case "memory_write" -> "写入长期记忆（会注入后续对话）";
            case "backfill_data" -> "深度回补行情/财务数据";
            case "rebuild_periods" -> "重建周/月线";
            case "create_research_task" -> "创建定时研究任务";
            case "update_research_task" -> "修改定时研究任务";
            case "run_research_task" -> "立即试跑定时研究任务";
            case "delete_research_task" -> "删除定时研究任务（不可恢复）";
            case "submit_backtest" -> "提交组合回测（分钟级计算）";
            case "submit_calibration" -> "提交权重标定（多轮回测）";
            case "save_calibration" -> "保存标定提案";
            case "export_research_report" -> "导出研究报告文件";
            case "watchlist_add" -> "加入自选";
            case "watchlist_remove" -> "移出自选";
            case "watchlist_set_context" -> "更新自选关注信息";
            case "thesis_save" -> "保存投资论点";
            case "thesis_close" -> "关闭投资论点";
            case "research_note_save" -> "保存研究笔记";
            case "settle_invalidation" -> "结案失效验证单";
            case "mcp_call_tool" -> "调用外部 MCP 工具";
            default -> tool;
        };
    }

    /** 审批卡摘要：挑人类关心的参数，避免把整段 JSON 糊到用户脸上。 */
    public static String approvalSummary(String toolArgsJson) {
        if (toolArgsJson == null || toolArgsJson.isBlank() || "{}".equals(toolArgsJson.strip())) {
            return "无参数";
        }
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(toolArgsJson);
            if (o == null) return truncate(toolArgsJson, 180);
            var keys = List.of("code", "codes", "name", "id", "tool", "type", "key",
                "title", "strategy", "start", "end", "since", "all", "note", "command",
                "target", "instrument", "depth", "waitSeconds");
            var parts = new ArrayList<String>();
            for (String k : keys) {
                Object v = o.get(k);
                if (v == null) continue;
                String s = String.valueOf(v).strip();
                if (s.isEmpty()) continue;
                parts.add(k + "=" + truncate(s, 60));
                if (parts.size() >= 4) break;
            }
            return parts.isEmpty() ? truncate(o.toString(), 180) : String.join(" · ", parts);
        } catch (Exception e) {
            return truncate(toolArgsJson, 180);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String v = s.replace('\n', ' ').strip();
        return v.length() <= max ? v : v.substring(0, max) + "…";
    }

    /** 网关可能把回答包进任意形状的 JSON —— 取最长的字符串值当回答。 */
    /** LLM 网关回复四段兜底提取：reply → error → content → 最长字符串 → toString。 */
    private static String extractReply(JsonObject t) {
        String reply = t.getString("reply");
        if (reply == null || reply.isBlank()) reply = t.getString("error");
        if (reply == null || reply.isBlank()) reply = t.getString("content");
        if (reply == null || reply.isBlank()) reply = longestString(t);
        if (reply == null || reply.isBlank()) reply = t.toString();
        return reply;
    }

    private static String longestString(JsonObject t) {
        String best = null;
        for (String k : t.keySet()) {
            if (t.get(k) instanceof String v && (best == null || v.length() > best.length()))
                best = v;
        }
        return best;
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

    private static String chatPrompt() {
        var sb = new StringBuilder();
        sb.append("你是 free-harness 的智能选股助手，用中文与用户对话。\n");
        // 工具核验/来源标注/推断标注等循环纪律由 AgentRunner Rules 统一携带——
        // 不在此重复（cindy："不要为相同产品规则维护多份文本"）
        sb.append("## 会话规则\n");
        sb.append("- 写入类工具（自选/预警/memory_write/结案/回测提交）仅在用户本轮明确要求时调用；"
            + "调用立即生效。\n");
        sb.append("- 本会话最多 ").append(CHAT_MAX_TURNS)
            .append(" 轮工具调用：需要的只读查询一次并行发起，拿到结果直接回答。\n");
        sb.append('\n').append(com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity()).append('\n');
        sb.append("\n## 工具选择（优先用专用工具）\n");
        sb.append("- 单只股票\"现在怎么样/上次诊断说什么\" → `get_pulse`（行情+最近诊断一次拿全）；"
            + "要新结论用 `run_diagnosis`；查历史用 `get_latest_diagnosis`/`get_diagnosis_trend`（不触发新诊断）。\n");
        sb.append("- 诊断任务在跑（状态 running）时，用 `get_diagnosis_progress` 查当前节点/已完成节点/耗时/预算；"
            + "需要中止用 `cancel_diagnosis`（可按 mode）。不要只凭耗时猜卡死；"
            + "不要在工具清单之外声称某个工具存在（工具是否存在以实际 tools/tool_search 回包为准）。\n");
        sb.append("- 多只股票横向对比（\"A 和 B 哪个更值得买\"）→ 用 `compare_diagnoses`；"
            + "不要自己拼 get_quote/get_valuation_history/get_indicator 逐只查。\n");
        sb.append("- 全市场筛选（金叉/连涨/新高/涨幅区间/放量）→ 用 `screen_stocks`；"
            + "它基于本地日线计算、毫秒级，不走实时行情。\n");
        sb.append("- 数据覆盖/缺口/数据源健康 → `data_status`；单股补当前缺口用 `ensure_data`；"
            + "深度/全市场回填用 `backfill_data`（异步、需用户审批），进度用 `get_job_status`，"
            + "触发后可继续对话。\n");
        sb.append("- 多只票一次报价 → `batch_quotes`（不要循环 get_quote）。\n");
        sb.append("- 动量/AIGU 策略筛选 → `screen_strategy`（自动回退最近评分日期并标 staleDays）；"
            + "AIGU 候选必须再调 `aigu_diagnose` 确认，不能只看 aiguScore。\n");
        sb.append("- 自选/预警 → `list_watchlist`（含预警状态）/`watchlist_add`（可带 "
            + "note/trigger/alertTarget）/`watchlist_set_context`/`watchlist_remove`；"
            + "note 只写长期逻辑，不要把 lastDiagnosis/现价/分位等会过期的快照写进去；"
            + "预警目标价必须与现价方向一致（跌破价低于现价、升破价高于现价）。"
            + "失效条件复核 → `list_invalidations`/`settle_invalidation`。\n");
        sb.append("- 批量分析自选（\"把自选都分析一遍\"）→ `batch_analyze`（异步），进度 `get_batch_status`。\n");
        sb.append("- 过往认知 → `memory_search`；值得长期保留的认知用 `memory_write` 沉淀。\n");
        sb.append("- 用户明确要设置/修改投资画像 → `update_profile`（风险/期限/风格/总资金/单票上限"
            + "五项必填；缺项先问，不要用 memory_write 代替画像）。\n");
        sb.append("- 用户上传的文档或此前抓取的网页内容 → `search_documents` 按片段检索；"
            + "引用时标明来源/标题/片段号，不要把片段当全文。\n");
        sb.append("- 长期/多步目标（持续跟踪、先…再…、分阶段完成）→ `goal_create` 建档；"
            + "每次推进后用 `goal_update` 写 progress/next_step，达成或受阻时更新 status；"
            + "同一会话只有一个目标，不要重复创建。\n");
        sb.append("- TUI 只读视图（账号/持仓/预警/状态/指标/角色/工具目录/覆盖）→ `tui_command`；"
            + "会话切换、附件、密钥等客户端命令不能由对话代执行。\n");
        sb.append("\n## 输出\n直接用中文纯文本回答；不要输出 JSON、字段名或过程说明。"
            + "若网关强制 JSON，只输出 {\"reply\":\"<完整中文回答>\"}。\n");
        // 数据口径段固定放在**最后**：前缀仍逐字节稳定（prompt 缓存不失效）
        sb.append("\n## 数据口径（回答必须说明）\n");
        sb.append("工具返回里带 source/asOf/degraded 时，回答里**必须说明**："
            + "数据来自哪个源、截至哪天、是否降级及原因；"
            + "降级时不要让用户以为拿到的是实时主源数据。\n");
        return sb.toString();
    }

    /** 当前目标注入段；无目标返回 null（PromptSections 忽略空段）。 */
    private String goalContext(String sessionId) {
        Goal goal = goals.get(sessionId);
        return goal == null ? null : goal.renderPrompt();
    }

    /**
     * 长期记忆会话快照（cindy stable/context/volatile 三层装配的 context 层）。
     *
     * <p>快照语义对标其 MEMORY.md：「会话启动时快照，rewind 不刷新」——本实现
     * 首次注入时快照（query=null 只出账户级策展索引段），整个会话复用同一份，
     * system 前缀逐字节稳定。空串也是合法快照（已查过、确实无记忆），与 null
     * （从未快照）区分——否则无记忆的会话会每轮重查。
     */
    private String memorySnapshotCtx(String sessionId, String account) {
        String snap = chatMemory.memorySnapshot(sessionId);
        if (snap != null) return snap;
        String ctx;
        try {
            ctx = com.jujin.harness.infra.memory.MemoryContextBuilder.build(
                memoryStore, account, null, 900);
        } catch (Exception e) {
            // 记忆是可选上下文：数据采集持写事务时 DB 读会被拒，不能因此整条对话失败；
            // 本次不写快照，下一轮再试（写空快照会让整个会话永久丢记忆）。
            LOG.warn("长期记忆快照读取失败（本轮跳过，不缓存）: {}", e.getMessage());
            return "";
        }
        chatMemory.noteMemorySnapshot(sessionId, ctx);
        return ctx;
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
     * 审批卡片（宿主渲染所需事实 + 人类可读摘要）。
     *
     * <p>{@code callId} 必须原样回传；{@code alwaysAsk} 为 true 的卡不提供
     * 「总是允许」选项（不可恢复/重资源/资金类操作）。
     */
    public record ApprovalCard(String callId, String toolName, String title, String summary,
                               String argsJson, String reason, boolean alwaysAsk,
                               String expiresAt) {}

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
            String streamUrl,
            String sessionId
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

        record ErrorResponse(String text, String condition) implements ChatResponse {}

        /** 会话忙/有未决审批：本次输入未受理，历史与运行态均未改动。 */
        record BusyResponse(String text, String sessionId, int pendingHitl)
            implements ChatResponse {}

        /** 工具轨迹 — agent 用了什么工具/参数/结果摘要（前端 agent 化 F1 工具轨迹卡）。 */
        /**
         * 工具轨迹响应。{@code blocks} = 本轮 assistant 的结构化块序列
         * （text/tool_use/tool_result），由 chat() 落会话历史（block delta 模型）。
         */
        record ToolTraceResponse(String text, String sessionId,
                                 List<com.jujin.harness.agent.runner.AgentRunner.ToolUse> tools,
                                 List<MessageBlock> blocks)
                implements ChatResponse {
            /** v1 兼容（无块）。 */
            ToolTraceResponse(String text, String sessionId,
                              List<com.jujin.harness.agent.runner.AgentRunner.ToolUse> tools) {
                this(text, sessionId, tools, List.of());
            }
        }

        /** 审批请求 — 一批工具调用待人工批准；前端逐张渲染卡片，经
         *  POST /api/chat/hitl/respond 回传决定，全部决策齐备后恢复对话。 */
        record ApprovalResponse(String text, String sessionId, String batchId,
                                List<ApprovalCard> cards, String toolCallId,
                                String toolName, String toolArgsJson) implements ChatResponse {}

        static ChatResponse approvalRequest(String sessionId, String batchId,
                                            List<ApprovalCard> cards) {
            var list = cards == null ? List.<ApprovalCard>of() : List.copyOf(cards);
            var sb = new StringBuilder();
            sb.append("⏸ 需要你的批准才能执行 ").append(list.size()).append(" 个工具调用：\n");
            for (int i = 0; i < list.size(); i++) {
                var c = list.get(i);
                sb.append(i + 1).append(". ").append(c.title()).append(" · ").append(c.toolName())
                  .append("\n   参数：").append(c.summary());
                if (c.reason() != null && !c.reason().isBlank())
                    sb.append("\n   原因：").append(c.reason());
                if (c.alwaysAsk())
                    sb.append("\n   ⚠ 高风险操作：每次都需要确认");
                sb.append("\n");
            }
            var first = list.isEmpty() ? null : list.get(0);
            return new ApprovalResponse(sb.toString().strip(), sessionId, batchId, list,
                first != null ? first.callId() : null,
                first != null ? first.toolName() : null,
                first != null ? first.argsJson() : "{}");
        }

        // Factory methods
        static ChatResponse text(String text) {
            return new TextResponse(text);
        }

        static ChatResponse diagnosis(String text, DiagnosisResult result) {
            return new DiagnosisResponse(text, result);
        }

        static ChatResponse diagnosisStreaming(String text, String code, Market market,
                                               String streamUrl, String sessionId) {
            return new DiagnosisStreamingResponse(text, code, market, streamUrl, sessionId);
        }

        static ChatResponse profileGuidance(ProfileGuidanceAgent.GuidanceResponse guidance) {
            return new ProfileGuidanceResponse(guidance);
        }

        static ChatResponse recommendations(String text,
                                           List<StyleBasedStockPicker.StockRecommendation> recs) {
            return new RecommendationsResponse(text, recs);
        }

        static ChatResponse busy(String sessionId, int pendingHitl, String text) {
            return new BusyResponse(text, sessionId, pendingHitl);
        }

        static ChatResponse error(String text) {
            return new ErrorResponse(text, "other");
        }

        static ChatResponse error(String text, String condition) {
            return new ErrorResponse(text, condition);
        }
    }
}
