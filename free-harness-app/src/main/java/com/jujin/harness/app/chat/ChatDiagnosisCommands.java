package com.jujin.harness.app.chat;

import com.jujin.harness.app.chat.ChatAgent.ChatListener;
import com.jujin.harness.app.chat.ChatAgent.ChatResponse;
import com.jujin.harness.app.chat.session.ChatSessionRepository;
import com.jujin.harness.app.diagnosis.DiagnosisRunService;
import com.jujin.harness.app.profile.UserProfileStore;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.store.AccountStore;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Diagnosis-oriented chat commands extracted from ChatAgent (KD-06 trigger cleanup):
 * quick PM-loop diagnosis, same-day report reuse, deep DAG routing, diagnosis result
 * recording and async diagnosis message delivery.
 *
 * <p>Session lifecycle/journal/sidecar concerns stay in ChatAgent, supplied through the
 * append callback; this class owns only diagnosis command decisions and rendering.</p>
 */
final class ChatDiagnosisCommands {

    private static final Logger LOG = LoggerFactory.getLogger(ChatDiagnosisCommands.class);
    static final String DEEP_DIAGNOSIS_STYLE = "momentum";

    private final ChatSessionRepository chatMemory;
    private final JsonlDiagnosisStore diagnosisStore;
    private final ChatRunCoordinator coordinator;
    private final DiagnosisRunService diagnosisRunService;
    private final UserProfileStore profileStore;
    private final Supplier<AccountStore> accountStoreSupplier;
    private final BiConsumer<String, ChatMessage> appendMessage;

    ChatDiagnosisCommands(ChatSessionRepository chatMemory,
                          JsonlDiagnosisStore diagnosisStore,
                          ChatRunCoordinator coordinator,
                          DiagnosisRunService diagnosisRunService,
                          UserProfileStore profileStore,
                          Supplier<AccountStore> accountStoreSupplier,
                          BiConsumer<String, ChatMessage> appendMessage) {
        this.chatMemory = chatMemory;
        this.diagnosisStore = diagnosisStore;
        this.coordinator = coordinator;
        this.diagnosisRunService = diagnosisRunService;
        this.profileStore = profileStore;
        this.accountStoreSupplier = accountStoreSupplier;
        this.appendMessage = appendMessage;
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
    ChatResponse handleDiagnosis(String userId, String account, boolean explicitAccount,
                                 IntentClassifier.Classification classification,
                                 ChatListener listener,
                                 java.util.List<ChatAttachments.Attachment> attachments) {
        String code = (String) classification.entities().get("code");
        if (code == null || code.isBlank()) {
            return ChatResponse.text("请问您想诊断哪只股票？请提供股票代码或名称。");
        }

        Market market = Market.CN;

        // 当日已有「正式诊断」才回显——历史结论（上周/上月）必须重新分析，
        // 不能当成今天的结果（loadLatest 是"最近一次"语义，见 loadToday 注释）
        // 同日报表只回显“没有新材料”的追问；带附件重问必须重跑，不能拿旧报告冒充。
        // 显式账户请求一律不复用同日正式报告：正式报告没有账户归属字段，
        // 切换账户后复用会把 A 的结论展示给 B（审计 P3 #21）。无账户的 TUI 保留回显。
        boolean hasNewMaterial = attachments != null && !attachments.isEmpty();
        Optional<Map<String, Object>> existing = shouldReuseSameDayReport(hasNewMaterial, explicitAccount)
            ? diagnosisStore.loadToday(code, market, "trend") : Optional.empty();
        if (existing.isPresent()) {
            Map<String, Object> diag = existing.get();
            String report = formatDiagnosisResultFromMap(code, diag);
            LOG.info("Returning existing diagnosis for {}", code);
            return ChatResponse.textReport("📊 " + code + " 的当日诊断结果：\n\n" + report,
                reportMap(diag, "当日诊断结果", true,
                    "如需重新诊断请回复：重新诊断 " + code));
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
            "pm-loop", account, null,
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
        String reportHint = outcome.result() != null && outcome.result().degraded()
            ? "如需完整诊断请回复「深度诊断 " + code + "」"
            : "需要正式诊断（含投资计划/仓位/复盘跟踪）请回复「深度诊断 " + code + "」";
        Map<String, Object> report;
        if (outcome.isCached()) {
            report = reportMap(outcome.cached().get(), "快速分析", false, reportHint);
        } else {
            report = reportMap(outcome.result(), "快速分析", false, reportHint);
        }
        if (report != null) report.put("investStyle", styleName);
        return report != null
            ? ChatResponse.textReport("📊 " + code + " 的快速分析：\n\n" + body + degradedNote, report)
            : ChatResponse.text("📊 " + code + " 的快速分析：\n\n" + body + degradedNote);

    }

    /** 收集 TUI 结构化报告所需字段；不影响旧 text 回退路径。 */
    private static Map<String, Object> reportMap(Map<String, Object> diag, String viewLabel,
                                                  boolean detail, String hint) {
        if (diag == null) return null;
        var m = new java.util.LinkedHashMap<String, Object>(diag);
        m.put("viewLabel", viewLabel);
        m.put("detail", detail);
        m.put("hint", hint == null ? "" : hint);
        return m;
    }

    private static Map<String, Object> reportMap(com.jujin.harness.diagnosis.DiagnosisResult r,
                                                  String viewLabel, boolean detail, String hint) {
        if (r == null) return reportMap(Map.of(), viewLabel, detail, hint);
        var m = new java.util.LinkedHashMap<String, Object>(toBriefMap(r));
        m.put("failedNodes", r.failedNodes());
        m.put("orchestration", r.orchestration());
        m.put("dissentRuling", r.dissentRuling());
        m.put("investmentPlan", r.investmentPlan());
        m.put("tradingPlan", r.tradingPlan());
        m.put("riskDebateSummary", r.riskDebateSummary());
        m.put("debateSummary", r.debateSummary());
        m.put("assumptions", r.assumptions());
        return reportMap(m, viewLabel, detail, hint);
    }

    /** 无新材料且无显式账户时才复用同日正式报告；显式账户可能属于另一账户。 */
    static boolean shouldReuseSameDayReport(boolean hasNewMaterial, boolean explicitAccount) {
        return !hasNewMaterial && !explicitAccount;
    }

    /** 用户是否明确要正式诊断（深度/完整/出报告/带计划）——否则走 PM 编排。 */
    static boolean isDeepDiagnosisRequest(String message) {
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
    ChatResponse handleDeepDiagnosis(String code, Market market, String sessionId,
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
            var store = accountStoreSupplier.get();
            if (store != null && accountId != null && !accountId.isBlank()) {
                var a = store.account(accountId);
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
            appendMessage.accept(sessionId, ChatMessage.assistant(prefix + "\n\n" + body));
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
                    appendMessage.accept(sessionId, ChatMessage.assistant(text));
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

}
