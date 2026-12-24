package com.jujin.harness.diagnosis;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockInfo;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.ReviewPolicy;
import com.jujin.harness.agent.tool.ToolRuntime;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PM 编排诊断 — **不跑 DAG 的诊断执行策略**（2026-11-08）。
 *
 * <p>与 {@link DiagnosisGraph}（23/26-31 节点的固定图）并列的第二种执行形态：
 * 一次工具循环里，PM 自己决定要不要看数据、要不要问分析师、问几个、问谁，
 * 然后直接给结论。没有 flow engine 求值、没有契约键、没有 completeness gate、
 * 没有 plan/trader/observer 固定节点。
 *
 * <p><b>落账本但不进正式序列（2026-11-18 审计 P0-2 收口，语义更新）</b>：产出带
 * {@code orchestration = "pm-loop"} 标记持久化（缓存/防重/事后可查），但正式序列
 * 消费方——{@code existsToday}（批量跳过）、{@code loadToday}（当日回显）、复盘
 * 序列——只认 DAG 条目，quick 结果不冒充正式诊断、不污染复盘与置信度校准。
 * 落账带指纹，同日同配置二跑按指纹去重。
 *
 * <p><b>禁止用于回测/批量</b>：那两条路径必须逐日可复现，工具循环的不确定性
 * 会让同一配置两次跑出不同结果。
 *
 * <p>与 DAG 路径共享的能力：{@code ask_analyst}（定向追问 7 个分析师）、
 * {@code data_status}（本地数据目录）、{@code web_*}（联网核验）、
 * {@code memory_search}（过往认知）。
 */
public final class PmLoopDiagnosis {

    private static final Logger LOG = LoggerFactory.getLogger(PmLoopDiagnosis.class);

    /** 工具循环轮数上限 — 追问 + 数据查询够用，防跑飞。 */
    private static final int MAX_TURNS = 10;

    /** Host evidence block budget in the first user message; dynamic data never enters system prompt. */
    static final int EVIDENCE_PROMPT_MAX_CHARS = 4_000;

    /** 墙钟 deadline（分层看门狗 L2）— 兜住 LLM×工具超时的最坏组合；外层 chat 无 run 级预算。 */
    private static final long PM_DEADLINE_MS = 10 * 60_000L;

    /** PM 编排的工具面：只给"问人 + 查数据 + 查行情估值 + 收口"，不给写操作。
     *  2026-11-16 加 quotes——此前 PM 没有任何报价/估值工具，只能拿新闻搜索
     *  绕路找股价（云南白药案例烧掉 4/10 轮），最终估值证据全部缺口。 */

    /** PM 身份（中文）——preamble 与指纹共用一份。 */
    private static final String PM_IDENTITY_ZH = "投资决策负责人（PM）";

    /**
     * preamble 的自主性/取证纪律段（A9 静态段）——preamble() 渲染与
     * {@link #promptFingerprint()} 指纹消费**同一份常量**：改正文即改指纹，
     * 不靠"记得同步"的人工纪律。
     */
    private static final String PREAMBLE_DISCIPLINE =
        "\n## 你可以在本轮自主决定做什么\n"
        + "- 每个分析师只在必要时问询，抓住核心矛盾，不追求覆盖完整\n"
        + "- 数据查询优先本地库；本地没有再用联网工具\n"
        + "- ask_analyst 有次数上限，问之前想清楚要验证什么\n"
        + "- 现价/涨跌/PE/PB/估值分位/股息率一律用 get_quote 与 get_valuation_history 取证，"
        + "不要用新闻搜索找价格——新闻数字二手且常过时\n"
        + "- get_valuation_history 直接给 PE/PB 近5年分位与近12月股息率，"
        + "价值/逆向判断安全边际时优先用它\n\n";

    /**
     * PM loop 的静态 prompt 指纹（审计 2026-11-18-R2 A9）——诊断缓存 logicHash 消费。
     *
     * <p>覆盖：SPEC（id/title/abilityIds/objective/successCriteria）、preamble 静态段
     * （身份句/取证纪律/取价规则/数据免疫）、outputSpec 完整文本（JSON 模板 +
     * 完整性自检）、以及<b>工具面 schema</b>（LLM 可见的 ToolDef
     * name/description/schema——改工具描述即失效缓存）。
     * 不含运行期数据（code/name/日期/工具查询结果）——那些由 dataFingerprint 覆盖。
     *
     * <p>为什么单独一个方法：preamble/outputSpec/工具面是私有实现，靠"改 prompt 记得同步
     * SPEC"这种人工纪律必漏；把可达文本集中在此，改 prompt 时只要它参与渲染就自动失效。
     */
    static String promptFingerprint() {
        var sb = new StringBuilder();
        sb.append(SPEC.id()).append('\u0000').append(SPEC.title())
          .append('\u0000').append(SPEC.abilityIds())
          .append('\u0000').append(SPEC.objective())
          .append('\u0000').append(SPEC.successCriteria())
          .append('\u0000').append(com.jujin.harness.diagnosis.prompt.RoleSpec.openingZh(PM_IDENTITY_ZH))
          .append('\u0000').append(PREAMBLE_DISCIPLINE)
          .append('\u0000').append(com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity())
          .append('\u0000').append(outputSpec())
          .append('\u0000').append(toolSchemaFingerprint());
        return sb.toString();
    }

    /**
     * 工具面 schema 指纹（A9）——以 null 依赖实例化 SPEC 引用的五个能力，
     * 哈希 LLM 可见的 ToolDef 元数据（name/description/inputSchema）。
     * executor lambda 不进模型上下文，不哈希。构建期不解引用依赖（deps 只进
     * executor 闭包），null 安全。
     */
    private static String toolSchemaFingerprint() {
        var sb = new StringBuilder();
        for (var a : new com.jujin.harness.agent.ability.Ability[]{
                new com.jujin.harness.diagnosis.ability.ResearchOrchestrationAbility(null),
                new com.jujin.harness.market.ability.QuotesAbility(null, null, null, null, null),
                new com.jujin.harness.market.ability.MarketDataAbility(null, null, null),
                new com.jujin.harness.market.ability.DataRouterAbility(null, null),
                new com.jujin.harness.infra.memory.MemoryAbility(null)}) {
            for (var t : a.tools(com.jujin.harness.agent.ability.Ability.Bindings.of(java.util.Map.of()))) {
                sb.append(t.name()).append('\u0001').append(t.description())
                  .append('\u0001').append(t.inputSchemaMap()).append('\u0000');
            }
        }
        return sb.toString();
    }

    static final AgentSpec SPEC = AgentSpec.of("pm-loop", "PM 编排诊断",
        List.of("orchestration", "quotes", "market-data", "data-router", "memory"),
        "判断这只股票当前是否值得买入/持有/卖出，并给出可证伪的失效条件。"
            + "先用最少的数据和分析师问询建立证据链，矛盾处定向追问，不要为了完整而穷举。",
        "结论必须包含：五档决策、置信度、关键依据（一句话）、失效条件（可观测/可量化）。"
            + "至少查证一次数据或问询一次分析师；不确定时给 HOLD 并说明缺什么。");

    private final AbilityRegistry abilities;
    private final ToolRuntime toolRuntime;
    private final LlmClient thinkingLlm;
    private final com.jujin.harness.market.store.CachedDataReader dataStore;
    private final com.jujin.harness.market.service.MarketDataFacade dataService;
    private final ReviewPolicy reviewPolicy;

    @Inject
    public PmLoopDiagnosis(AbilityRegistry abilities,
                           ToolRuntime toolRuntime,
                           @Inject("thinking") LlmClient thinkingLlm,
                           com.jujin.harness.market.store.CachedDataReader dataStore,
                           com.jujin.harness.market.service.MarketDataFacade dataService,
                           ReviewPolicy reviewPolicy) {
        this.abilities = abilities;
        this.toolRuntime = toolRuntime;
        this.thinkingLlm = thinkingLlm;
        this.dataStore = dataStore;
        this.dataService = dataService;
        this.reviewPolicy = reviewPolicy;
    }

    /**
     * 跑一次 PM 编排诊断。
     *
     * @param code   已归一化的 6 位代码
     * @param market 市场（当前恒 CN）
     * @param styleCtx 投资风格上下文（可空）
     * @param listener 进度事件（可空；对话路径通常传 null）
     */
    public DiagnosisResult diagnose(String code, Market market, String styleCtx,
                                    DiagnosisEvent.Listener listener) {
        return diagnose(code, market, styleCtx, listener, null, null, null, null);
    }

    /**
     * 带附件/账户的 PM 编排诊断（看图诊股，2026-11-14）。
     *
     * @param imageDataUrls 图片 data URL（≤3 张；多模态 content parts——行情截图/K线图
     *                      随"分析下 600519"进 PM 循环；网关不支持视觉时去图重试一次）
     * @param docText       文档类附件抽取文本（随轮注入 prompt，预算由调用方控制）
     * @param toolObserver  工具调用观察者（chat SSE 轨迹卡实时性；null = 静默）
     * @param account       记忆工具账户域（run 绑定 account；null = 并集口径）
     */
    public DiagnosisResult diagnose(String code, Market market, String styleCtx,
                                    DiagnosisEvent.Listener listener,
                                    java.util.List<String> imageDataUrls, String docText,
                                    java.util.function.Consumer<com.jujin.harness.agent.runner.AgentRunner.ToolUse> toolObserver,
                                    String account) {
        return diagnose(code, market, styleCtx, listener, imageDataUrls, docText,
            toolObserver, account, null);
    }

    /**
     * Full overload: hosts pass the same PIT evidence pack that will be attached to the
     * result so the PM can use it before deciding. The block goes in the first USER
     * message (not the stable system preamble).
     */
    public DiagnosisResult diagnose(String code, Market market, String styleCtx,
                                    DiagnosisEvent.Listener listener,
                                    java.util.List<String> imageDataUrls, String docText,
                                    java.util.function.Consumer<com.jujin.harness.agent.runner.AgentRunner.ToolUse> toolObserver,
                                    String account,
                                    com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack evidence) {
        long t0 = System.currentTimeMillis();
        // dataService 可为 null（单测只验编排契约时不接数据面）
        var identity = dataService != null
            ? dataService.resolveIdentity(code, market)
            : new com.jujin.harness.market.StockIdentity(code, code, market);
        String name = identity.name() != null ? identity.name() : code;
        StockInfo info = safeStockInfo(identity);

        // 运行绑定：code/market 让数据类工具直接可用；session 供按需补数
        var run = new java.util.LinkedHashMap<String, Object>();
        run.put("code", code);
        run.put("market", market);
        run.put("styleCtx", styleCtx != null ? styleCtx : "");
        if (account != null && !account.isBlank()) run.put("account", account);
        try {
            if (dataStore != null) run.put("session", dataStore.newSession(code, market, null));
        } catch (Exception e) {
            LOG.debug("DataFetchSnapshot 建立失败（忽略）: {}", e.getMessage());
        }

        var face = abilities.resolve(SPEC, Ability.Bindings.of(run));
        emit(listener, DiagnosisEvent.start("pm_loop", "PM 编排诊断", 5));

        try {
            // 循环执行器收编（P1-4）：与 ResearchManager agent 模式同款 runner——
            // maxTurns 保险丝不变，deadlineMs 补上墙钟层（P1-6 分层看门狗 L2）
            var runner = com.jujin.harness.diagnosis.runner.AgentRunnerFactory.runner(thinkingLlm, toolRuntime, abilities,
                reviewPolicy, new AgentRunner.RunBudget(MAX_TURNS, 300_000, PM_DEADLINE_MS));
            var opts = new AgentRunner.Options(preamble(info, name, code, market, styleCtx), outputSpec(),
                false, com.jujin.harness.diagnosis.runner.AgentRunnerFactory.safeObserver(toolObserver),
                null, "diagnosis");
            String textTurn = "请开始分析 " + code + "（" + name + "）。"
                + evidencePromptBlock(evidence)
                + (docText != null && !docText.isBlank()
                    ? "\n\n【附件内容】\n" + docText.strip() : "");
            Object userTurn = textTurn;
            boolean sawImages = imageDataUrls != null && !imageDataUrls.isEmpty();
            if (sawImages) {
                var parts = new java.util.ArrayList<java.util.Map<String, Object>>();
                parts.add(java.util.Map.of("type", "text", "text", textTurn
                    + "\n\n（随信附有行情截图——请先读图，把图中可见的价格/涨跌幅/图形形态"
                    + "与工具查询的数据交叉印证，再下结论）"));
                for (String url : imageDataUrls) {
                    parts.add(java.util.Map.of("type", "image_url",
                        "image_url", java.util.Map.of("url", url)));
                }
                userTurn = parts;
            }
            AgentRunner.RunReport report;
            try {
                report = runner.run(SPEC, Ability.Bindings.of(run), userTurn, opts);
            } catch (java.io.IOException e) {
                if (!sawImages) throw e;
                // 去图降级重试一次（模型可能不支持视觉输入）
                LOG.warn("PM loop 含图请求失败（{}）— 去图重试一次", e.getMessage());
                report = runner.run(SPEC, Ability.Bindings.of(run), textTurn
                    + "\n\n（附件图片未能解析——当前模型可能不支持视觉输入）", opts);
            }
            if (report.answer() == null)
                return fallback(code, name, info,
                    report.reason() == AgentRunner.StopReason.WRAPUP_TIMEOUT
                        ? "工具循环收尾超时（未给出结论）"
                        : "工具循环被守卫中止或异常终止: " + report.reason());
            var result = parseResult(code, name, info, parseAnswerJson(report.answer()), report.toolTrace());
            LOG.info("PM loop diagnosis done for {} in {} ms (tools={}, turns={}, reason={})",
                code, System.currentTimeMillis() - t0, face.tools().size(),
                report.turns(), report.reason());
            emit(listener, DiagnosisEvent.done("pm_loop", "PM 编排诊断", 100,
                result.decision().name(), result.reasoning()));
            return result;
        } catch (Exception e) {
            LOG.error("PM loop failed for {}: {}", code, e.getMessage(), e);
            return fallback(code, name, info, "PM 编排异常: " + e.getMessage());
        }
    }

    /** Evidence is host-authored, read-only context: keep it after the query and out of system prefix. */
    static String evidencePromptBlock(
            com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack evidence) {
        if (evidence == null) return "";
        return "\n\n## 宿主预计算证据（系统因子证据，固定快照）\n"
            + evidence.promptText(EVIDENCE_PROMPT_MAX_CHARS)
            + "\n以上证据由宿主本轮固定；引用时保留数值，不得自行重算或补造未列出的项目；"
            + "遇到缺失因子或证据质量标记时须在结论/失效条件中说明。";
    }

    /** AgentRunner 最终回答 → JSON：优先对象，纯文本包成 reply（与网关循环收尾同款）。 */
    private static JsonObject parseAnswerJson(String answer) {
        if (answer == null || answer.isBlank()) return JsonUtils.parseObject("{}");
        String a = answer.strip();
        if (a.startsWith("{")) {
            // 2026-11-18 修复：JsonUtils.parseObject 对畸形 JSON 抛 IAE（而非返回
            // null）——此前模型偶发输出畸形 JSON 时异常穿透成整跑失败（实测
            // "Expected ',' at index 92"）。捕获后按纯文本 reply 兜底：模型的分析
            // 正文仍在（decision 走默认 HOLD 降级），不再白烧整跑。
            try {
                JsonObject parsed = JsonUtils.parseObject(a);
                // 网关可能把上游原始响应体嵌进 content（实测 MiMo 网关偶发回 gpt-* 响应 JSON）
                if (parsed != null && !parsed.isEmpty() && parsed.get("choices") == null) return parsed;
            } catch (Exception e) {
                LOG.warn("PM final answer malformed JSON ({}), falling back to plain-reply", e.getMessage());
            }
        }
        return JsonUtils.parseObject("{\"reply\":" + JsonUtils.toJson(answer) + "}");
    }

    private DiagnosisResult parseResult(String code, String name, StockInfo info,
                                        JsonObject out,
                                        java.util.List<com.jujin.harness.agent.runner.AgentRunner.ToolUse> toolTrace) {
        String rawDec = out.getString("decision");
        var decision = DiagnosisResult.Decision.fromLlm(rawDec);
        if (decision == null) {
            LOG.warn("PM loop returned unrecognised decision \"{}\" — HOLD as degraded", rawDec);
            decision = DiagnosisResult.Decision.HOLD;
        }
        int conf = out.getInt("confidence") != null ? out.getInt("confidence") : 50;
        conf = Math.max(1, Math.min(100, conf));
        String reasoning = firstNonBlank(out.getString("reasoning"), out.getString("reply"), "");
        String keyFactor = firstNonBlank(out.getString("keyFactor"), out.getString("key_factor"), "");
        String invalidation = firstNonBlank(out.getString("invalidation"), "");
        String confidenceBasis = firstNonBlank(out.getString("confidenceBasis"), "");
        // 自述交叉校验（2026-11-17 根治第二道防线）：模型可能无视执行账本、仍在
        // 自述里声称工具失败（实测：4 次成功 ask_analyst 被说成"三次均报错"）。
        // 代码对照 toolTrace 判定，矛盾时在 basis 末尾追加权威更正（不改模型原文，
        // 但让下游读者看到事实）+ 记入 failedNodes。
        String selfClaimConflict = crossCheckSelfReport(confidenceBasis, toolTrace);
        if (!selfClaimConflict.isEmpty()) {
            LOG.warn("PM loop self-report contradicts execution ledger for {}: {}", code, selfClaimConflict);
            confidenceBasis = confidenceBasis + "\n【代码核对】" + selfClaimConflict;
        }
        // 新增：仓位与执行计划（2026-11-16 与 DAG 的 PM 输出对齐）
        int position = out.getInt("position") != null ? out.getInt("position") : 0;
        position = Math.max(0, Math.min(100, position));
        String plan = firstNonBlank(out.getString("plan"), "");
        // assumptions：数组或字符串都接受（轮次 3 修复 H2：getArray 对"存在但非数组"
        // 抛 IAE 会把整份诊断丢进 fallback——先 get() 再 instanceof 分派）
        String assumptions = "";
        Object assumptionsRaw = out.get("assumptions");
        if (assumptionsRaw instanceof com.jujin.freeway.commons.json.JsonArray arr) {
            if (!arr.isEmpty()) {
                var sb = new StringBuilder();
                for (int i = 0; i < arr.size(); i++) {
                    String a = arr.getString(i);
                    if (a != null && !a.isBlank()) sb.append(sb.length() > 0 ? "\n" : "").append("- ").append(a.strip());
                }
                assumptions = sb.toString();
            }
        } else if (assumptionsRaw != null) {
            assumptions = String.valueOf(assumptionsRaw).strip();
        }

        if (invalidation.isBlank()) {
            // 失效条件缺失 = 不可证伪 → 显式标记降级（不伪造）
            LOG.info("PM loop produced no invalidation for {} — flagged degraded", code);
        }

        // 完整性登记：与 DAG 的 CompletenessGate 同口径（键缺失即计入 failedNodes）
        var failed = new ArrayList<String>();
        if (invalidation.isBlank()) failed.add("pm_loop:missing_invalidation");
        if (plan.isBlank()) failed.add("pm_loop:missing_plan");
        if (assumptions.isBlank()) failed.add("pm_loop:missing_assumptions");
        if (decision != DiagnosisResult.Decision.HOLD && position <= 0) failed.add("pm_loop:missing_position");

        return new DiagnosisResult(code, name, com.jujin.harness.market.TimeUtils.nowCn().toString(), decision,
            BigDecimal.valueOf(conf), reasoning,
            List.of(),              // 无固定分析师报告集（工具循环按需问询）
            "",                     // 无辩论
            plan,                   // 执行计划（2026-11-16 补齐）
            "",                     // 无交易计划（trader 专属，PM loop 不产出）
            assumptions,            // 关键假设
            BigDecimal.valueOf(position),  // 建议仓位（与 DAG PM 对齐）
            info,
            keyFactor,
            "",                     // 无中立裁判
            invalidation,
            confidenceBasis,
            assumptions,
            "pm-loop",          // 执行策略：PM 编排（非 DAG）
            failed,
            !failed.isEmpty());
    }

    private DiagnosisResult fallback(String code, String name, StockInfo info, String reason) {
        return new DiagnosisResult(code, name, com.jujin.harness.market.TimeUtils.nowCn().toString(),
            DiagnosisResult.Decision.HOLD, BigDecimal.valueOf(0), reason,
            List.of(), "", "", "", "", BigDecimal.ZERO, info,
            "", "", "", "", "", "pm-loop", List.of("pm_loop:failed"), true);
    }

    private StockInfo safeStockInfo(com.jujin.harness.market.StockIdentity identity) {
        if (dataService == null) return null;
        try { return dataService.getStockInfo(identity); }
        catch (Exception e) { return null; }
    }

    /** system 前言 — Objective/Criteria/工具面由 AgentRunner 统一组装（prompt 前缀稳定性：除节迁移外文本未动）。 */
    private String preamble(StockInfo info, String name, String code,
                            Market market, String styleCtx) {
        var sb = new StringBuilder(1800);
        sb.append(com.jujin.harness.diagnosis.prompt.RoleSpec.openingZh(PM_IDENTITY_ZH))
          .append("目标：对 ").append(name).append("(").append(code)
          .append(") 给出当前是否值得买/持/卖，以及可证伪的失效条件。\n\n");

        sb.append(PREAMBLE_DISCIPLINE);

        if (info != null) {
            sb.append("## 已知道的基础信息\n");
            appendIf(sb, "行业", info.industry());
            appendIf(sb, "板块", info.board() != null ? info.board().name() : null);
            appendIf(sb, "概念", info.conceptTags() != null && !info.conceptTags().isEmpty()
                ? String.join("、", info.conceptTags()) : null);
            sb.append('\n');
        }
        if (styleCtx != null && !styleCtx.isBlank()) {
            sb.append("## 投资风格约束\n").append(styleCtx).append("\n\n");
        }
        // 工具返回的新闻/公告原文属不可信外部数据
        sb.append(com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity());
        return sb.toString();
    }

    /**
     * 输出格式约定（AgentRunner 原样追加到 system prompt 尾部）。
     *
     * <p>字段语义由 {@code PmOutputContract} 单源渲染（2026-11-17：此前与 DAG 的 pm()
     * 各写一套 JSON 模板靠注释人工对齐）。键名为裸键——parseResult 直接解析，
     * 与 DAG 的 llm_pm_* 前缀键语义对齐、键名各自独立（两路消费方不同）。
     * assumptions/plan 为 PM loop 独有字段（日常诊断完整性要求）；dissent 为
     * DAG 独有（有中立裁判输入）。
     *
     * <p>仍不落诊断账本（对话答案不是正式记录），但结构完整性足以支撑"日常诊断"。
     *
     * <p>全文静态（无运行期字段）——{@link #promptFingerprint()} 直接哈希本方法输出。
     */
    private static String outputSpec() {
        return "## 输出格式（必须是 JSON 对象，不要包 markdown 代码块）\n"
            + com.jujin.harness.diagnosis.prompt.PmOutputContract.loopJsonBlock() + "\n"
            + "## 完整性自检（输出前对照）\n"
            + "- invalidation 必须可观测可量化，写不出就说明缺哪类数据并降低 confidence\n"
            + "- assumptions 至少 1 条；plan 必须与 decision/position 一致\n"
            + "- 若因数据不足无法给出 plan，plan 写\"数据不足: <缺什么>\" 而不要留空\n";
    }

    private static void appendIf(StringBuilder sb, String label, String value) {
        if (value != null && !value.isBlank()) sb.append("- ").append(label).append(": ").append(value).append('\n');
    }


    /**
     * 自述与执行账本的交叉校验（2026-11-17）。
     *
     * <p>只处理**可判定的矛盾**：自述声称某工具"失败/报错/不可用"，而账本显示该工具
     * 全部调用成功 → 返回更正说明；否则返回空串（不臆测）。
     *
     * @return 矛盾说明（空 = 无矛盾或无法判定）
     */
    static String crossCheckSelfReport(String selfReport,
            java.util.List<com.jujin.harness.agent.runner.AgentRunner.ToolUse> trace) {
        if (selfReport == null || selfReport.isBlank() || trace == null || trace.isEmpty())
            return "";
        // "全部/均/所有" + 失败措辞 = 全称否定断言（可被逐工具计数证伪）
        boolean allClaim = selfReport.contains("全部") || selfReport.contains("均")
            || selfReport.contains("所有");
        boolean failClaim = selfReport.contains("报错") || selfReport.contains("失败")
            || selfReport.contains("不可用") || selfReport.contains("无法调用")
            || selfReport.contains("没能取到");
        if (!failClaim) return "";

        // 逐工具统计（2026-11-17 二次修复：真实事故是"6 次问询全部失败"而实际
        // 3 成功 3 因追问预算耗尽被拒——部分成功被概括成全部失败）
        var byTool = new java.util.LinkedHashMap<String, int[]>();
        for (var t : trace) {
            var c = byTool.computeIfAbsent(t.tool(), k -> new int[2]);
            if (t.status() == com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK) c[0]++;
            else c[1]++;
        }
        var contradictions = new java.util.ArrayList<String>();
        for (var e : byTool.entrySet()) {
            int okN = e.getValue()[0], failN = e.getValue()[1];
            // 匹配规则：①工具名被明确提及；或 ②全称断言（"全部/均/所有"+失败）
            // 且该工具确有成功——中文自述常用"分析师问询"而非工具名 ask_analyst，
            // 全称断言下任何工具的"全成功"都足以证伪。
            if (!selfReport.contains(e.getKey()) && !allClaim) continue;
            if (okN > 0 && (allClaim || failN == 0)) {
                contradictions.add(e.getKey() + " 实际成功 " + okN + "/共 " + (okN + failN));
            }
        }
        if (contradictions.isEmpty()) return "";
        return "自述声称工具失败，但账本显示：" + String.join("；", contradictions)
            + "。以账本为准，成功调用应计为已核验。";
    }

    private static String firstNonBlank(String... vals) {
        for (String v : vals) if (v != null && !v.isBlank()) return v;
        return "";
    }

    private static void emit(DiagnosisEvent.Listener l, DiagnosisEvent e) {
        if (l != null) { try { l.onEvent(e); } catch (Exception ignored) { } }
    }
}
