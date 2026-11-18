package com.jujin.harness.diagnosis.analyst;
import com.jujin.harness.diagnosis.role.Analyst;

import com.jujin.harness.diagnosis.role.AnalystRegistry;
import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.prompt.StyleDirectives;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataRequest;
import com.jujin.harness.market.store.DataFetchSnapshot;
import com.jujin.harness.market.store.CachedDataReader;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Template-method base for analyst implementations.
 *
 * <p>Subclasses implement only the hook methods:
 * {@link #buildContext}, {@link #callLlm}, {@link #prompt}, {@link #failMessage}.
 * The analyze() skeleton (timing, ctx extraction, memory, error handling,
 * NodeOutput.put) is handled here.
 *
 * <p><b>无实例可变状态</b>（审计修复 2026-09）：分析师 bean 是 IoC 单例，而 7 个角色
 * 在 DAG fork 出的虚拟线程上并发运行，多个诊断（双会话、scheduler auto_diag 撞用户
 * 请求、ReRun 撞流式）会交叉覆写旧实现的实例字段 — A 的 summary/session 可能落进
 * B 的报告。全部 per-run 状态收进 {@link Run}，按执行线程持有：analyze() 调用栈上的
 * 所有 hook（buildContext/callLlm/fetch/prompt）与 {@link NodeOutput#put} 读取都发生在
 * 同一线程，Run 在 finally 中移除，因此线程间零共享。
 */
public abstract class AnalystBase implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(AnalystBase.class);

    protected final LlmClient fastLlm;
    protected final DiagnosisMemory memory;

    /** Per-run state for one analyze() invocation. Never shared across threads. */
    protected static final class Run {
        final DataFetchSnapshot session;
        final CachedDataReader store;
        final String investStyle;
        String summary;
        String sentiment;
        int confidence = 50;

        Run(DataFetchSnapshot session, CachedDataReader store, String investStyle) {
            this.session = session;
            this.store = store;
            this.investStyle = investStyle;
        }
    }

    private static final ThreadLocal<Run> CURRENT = new ThreadLocal<>();

    /** 本次运行的会话数据（collect 节点注入）— analyze() 栈外为 null。 */
    protected static DataFetchSnapshot dataSession() {
        var r = CURRENT.get();
        return r != null ? r.session : null;
    }

    /** 本次运行的数据仓储 — analyze() 栈外为 null。 */
    protected static CachedDataReader dataStore() {
        var r = CURRENT.get();
        return r != null ? r.store : null;
    }

    /** 本次运行的投资风格 id — analyze() 栈外为 null。 */
    protected static String investStyle() {
        var r = CURRENT.get();
        return r != null ? r.investStyle : null;
    }

    protected AnalystBase(LlmClient fastLlm, DiagnosisMemory memory) {
        this.fastLlm = fastLlm;
        this.memory = memory;
    }

    /** Marker so downstream consumers can tell a pruned role from a failed one. */
    public static final String SKIP_LIGHT_PREFIX = "[浅度模式跳过] ";

    /**
     * Style-weight floor below which a role is dropped in light mode. Roles at or
     * above this weight always run; below it the style has explicitly declared the
     * dimension to be background (e.g. value → hot_money 0.3).
     */
    private static final double LIGHT_MODE_MIN_WEIGHT = 0.6;

    /**
     * Whether this role should be pruned for the current run. Only applies to light
     * mode, and only when the active style down-weights the role. Read via the role's
     * own weight so the rule stays in one place ({@code InvestStyleProfile}).
     */
    private boolean shouldSkipForLightMode(FlowContext ctx) {
        String mode = ctx.<String>getAs(DiagnosisKeys.MODE);
        if (!"light".equals(mode)) return false;
        String styleCtx = ctx.<String>getAs(DiagnosisKeys.INVEST_STYLE_CTX);
        if (styleCtx == null || styleCtx.isBlank()) return false;
        return AnalystRegistry.weightFor(node(), styleCtx) < LIGHT_MODE_MIN_WEIGHT;
    }

    @Override public String summary()    { var r = CURRENT.get(); return r != null ? r.summary : null; }
    @Override public String sentiment()  { var r = CURRENT.get(); return r != null ? r.sentiment : null; }
    /** Analyst's self-assessed confidence (0-100), -1 outside a run. */
    @Override public int confidence()    { var r = CURRENT.get(); return r != null ? r.confidence : -1; }

    /* ── Template method ────────────────────────────────────── */

    @Override
    public void analyze(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code  = ctx.getAs(DiagnosisKeys.CODE);
        String name  = ctx.<String>getAs(DiagnosisKeys.NAME);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        var run = new Run(
            ctx.<DataFetchSnapshot>getAs(DiagnosisKeys.DATA_SESSION),
            ctx.<CachedDataReader>getAs(DiagnosisKeys.DATA_STORE),
            ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_ID, "value"));
        CURRENT.set(run);
        LOG.info("{} analyst starting for {}", label(), code);
        try {
            if (!supportsMarket(market)) {
                run.sentiment = "neutral";
                run.summary = skipMessage(market);
                NodeOutput.put(ctx, this);
                ctx.put(DiagnosisKeys.error(node()), "跳过");
                return;
            }

            // Light mode prunes roles the active style treats as background: running all
            // seven there made "light" cost almost as much as full while contributing
            // little (a value run does not need hot-money seats, a momentum run does not
            // need a valuation deep-dive). Contract keys are still written so the
            // completeness gate stays mode-aware rather than reporting a false shortfall.
            if (shouldSkipForLightMode(ctx)) {
                run.sentiment = "neutral";
                run.summary = SKIP_LIGHT_PREFIX + "该维度对当前流派的权重较低，浅度诊断中跳过";
                NodeOutput.put(ctx, this);
                ctx.put(DiagnosisKeys.error(node()), "浅度模式跳过");
                LOG.info("{} analyst skipped in light mode for {} (style={}, weight<{})",
                    label(), code, run.investStyle, LIGHT_MODE_MIN_WEIGHT);
                return;
            }

            String context = buildContext(ctx, code, name, market);
            if (memory != null) {
                String hist = memory.getAnalystContextForPrompt(code, node());
                if (!hist.isBlank())
                    context = hist + "\n\n---\n\n" + context;
            }

            JsonObject r = (maxAttempts() > 1)
                ? callLlmWithRetry(context, name, market)
                : callLlmOnce(context, name, market);

            if (r != null) {
                run.sentiment = com.jujin.harness.diagnosis.dag.Sentiments
                    .canonical(NodeOutput.nv(r, DiagnosisKeys.LLM_SENTIMENT, "neutral"));
                run.summary  = NodeOutput.nv(r, DiagnosisKeys.LLM_SUMMARY, "无分析");
                // 要点摘要（≤150 字）：manager 通读用；完整报告留给 ask_analyst 追问
                String digest = NodeOutput.nv(r, DiagnosisKeys.LLM_DIGEST, "");
                if (!digest.isBlank()) ctx.put(DiagnosisKeys.digest(node()), digest);
                run.confidence = parseConfidence(r.get(DiagnosisKeys.LLM_CONFIDENCE), run.confidence);
                // Falsification signal — what would prove this analyst wrong.
                String falsifier = NodeOutput.nv(r, DiagnosisKeys.LLM_FALSIFIER, "");
                if (!falsifier.isBlank()) ctx.put(DiagnosisKeys.falsifier(node()), falsifier);
                captureStructuredEvidence(ctx, node(), r);
            } else {
                run.sentiment = "neutral";
                run.summary  = failMessage();
                run.confidence = 0;
                ctx.put(DiagnosisKeys.error(node()), "retry exhausted");
            }
            NodeOutput.put(ctx, this);
            LOG.info("{} analyst done for {} ({} ms)", label(), code, System.currentTimeMillis() - t0);
        } finally {
            CURRENT.remove();
        }
    }

    /**
     * 报告 JSON 里"四消费字段之外"的结构化字段（keyLevels/trendStage/内在价值估算…）
     * 收入 evidence_ 槽 — 付费生成过的数值不再即生即弃，PM 先验表与计划核对可用（G2）。
     */
    static void captureStructuredEvidence(FlowContext ctx, String node, JsonObject r) {
        var extras = new java.util.LinkedHashMap<String, Object>();
        for (String k : r.keySet()) {
            if (CONSUMED_KEYS.contains(k)) continue;
            Object v = r.get(k);
            if (v == null) continue;
            String sv = String.valueOf(v);
            if (sv.isBlank() || "null".equals(sv)) continue;
            extras.put(k, v);
        }
        if (!extras.isEmpty()) {
            ctx.put(DiagnosisKeys.evidence(node),
                com.jujin.harness.diagnosis.prompt.PromptUtils.clip(
                    com.jujin.freeway.commons.json.JsonUtils.toJson(extras), 600));
        }
    }

    /** 消费键 = 分析师 JSON 契约核心键单源（DiagnosisKeys.ANALYST_CORE_KEYS）——
     *  此前手写一份且漏 llm_digest，导致 digest 重复流入 evidence_ 槽。 */
    private static final java.util.Set<String> CONSUMED_KEYS =
        java.util.Set.copyOf(com.jujin.harness.diagnosis.dag.DiagnosisKeys.ANALYST_CORE_KEYS);

    /** LLM 置信度宽松解析：容忍 "75%" / "85.5"，钳制 0-100，失败沿用前值。 */
    static int parseConfidence(Object raw, int previous) {
        if (raw == null) return previous;
        var m = java.util.regex.Pattern.compile("-?\\d+(\\.\\d+)?").matcher(raw.toString());
        if (!m.find()) return previous;
        int v = (int) Math.round(Double.parseDouble(m.group()));
        return Math.max(0, Math.min(100, v));
    }

    private JsonObject callLlmOnce(String context, String name, Market market) {
        try {
            return callLlm(context, name, market);
        } catch (Exception e) {
            LOG.warn("{} analysis failed: {}", label(), e.getMessage());
            return null;
        }
    }

    private JsonObject callLlmWithRetry(String context, String name, Market market) {
        int attempts = maxAttempts();
        for (int a = 0; a < attempts; a++) {
            try {
                return callLlm(context, name, market);
            } catch (Exception e) {
                if (a == 0)
                    LOG.warn("{} retrying: {}", label(), e.getMessage());
                else
                    LOG.error("{} failed after {} attempts", label(), attempts, e);
            }
        }
        return null;
    }

    /* ── Hook methods ───────────────────────────────────────── */

    /** Build the LLM context string from raw ctx data. */
    protected abstract String buildContext(FlowContext ctx, String code, String name, Market market);

    /**
     * 执行 LLM 调用并返回解析后的 JSON。默认走 fast 模型 + 本角色 domain prompt；
     * 需要预搜索/换模型/多轮的角色（如 {@link AnalystPreSearch}）覆盖此方法
     * （2026-11-15：Market/Policy/Lockup 三处逐字相同的 override 已合并至此）。
     */
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        return fastLlm.chatStructured(prompt(market), context);
    }

    /**
     * The role's own domain prompt. Do NOT include style/discipline boilerplate —
     * {@link #prompt(Market)} composes that in automatically.
     */
    public abstract String domainPrompt(Market m);

    /**
     * Final system prompt = 共享前缀（风格 lens + 论证纪律 + 数据免疫）+ 角色 domain。
     *
     * <p>顺序即缓存：7 个 analyst 的共享段必须**排在 domain 之前**才能命中上游
     * prompt 前缀缓存（审计 2026-11-16：旧顺序 lens→domain→discipline→immunity
     * 使共享前缀仅 111 tok；新顺序提到 ~509 tok，7 次调用合计约 2.8k 可缓存）。
     * 与 AGENTS.md 的"prompt 前缀稳定性"纪律一致。
     *
     * <p>domain prompt 自带 JSON 输出契约（放最后一段，符合"输出格式在末尾"）。
     */
    /**
     * System prompt 组装（2026-11-17 RoleSpec 治理）：身份句由
     * {@link RoleSpec#opening()} 唯一提供，domainPrompt 只写 body（必答项/框架/
     * 输出契约）——此前 7 份 persona 各自写 "You are a ... analyst" 共 5 种句式。
     *
     * <p>段序（前缀稳定性）：lens → 论证纪律 → 数据免疫 → 身份句 → body。
     * lens 在最前是因为它按 style 变化但单次 run 内固定；共享纪律段在身份前，
     * 使 7 个分析师的共享前缀保持字节一致（缓存友好）。
     */
    protected final String prompt(Market m) {
        var spec = com.jujin.harness.diagnosis.prompt.RoleSpec.of(role());
        String opening = spec != null ? spec.opening() : "";
        return StyleDirectives.analystLens(investStyle())
            + "\n" + StyleDirectives.argumentDiscipline()
            + "\n" + StyleDirectives.dataImmunity()
            + (opening.isEmpty() ? "" : "\n" + opening)
            + "\n" + domainPrompt(m);
    }

    /** Fallback message when LLM call fails. */
    protected abstract String failMessage();

    /** Whether this analyst supports a given market (default true). */
    protected boolean supportsMarket(Market m) { return true; }

    /** Message when the market is not supported. */
    protected String skipMessage(Market m) { return ""; }

    /**
     * Max LLM call attempts at the node level (default 1). 审计 2.3 收口：
     * 重试统一由 {@code HttpLlmClient}（HTTP 状态退避 + 空包/解析重试）承担 —
     * 节点级翻倍重试只会叠乘最坏延迟与 token 支出。此钩子保留给数据可得性重试需求。
     */
    protected int maxAttempts() { return 1; }

    /**
     * Declare data requirements for this analyst.
     * Each DataRequest describes what topic, how fresh, and minimum items needed.
     * Override in subclasses to declare per-analyst data contracts.
     * Default: empty (no additional data requirements).
     */
    protected List<DataRequest> dataSpecs() { return List.of(); }

    // ── Shared utilities for subclasses ────────────────────────

    /**
     * Fetch items for a declared data spec through the run's {@link DataFetchSnapshot}.
     *
     * <p>The session/store are established by the collect node before any analyst
     * runs. If either is absent the pipeline is mis-wired, so this reports an
     * error and returns no data rather than silently analysing an empty context.
     */
    protected List<DataItem> fetch(DataRequest spec) {
        var session = dataSession();
        var store = dataStore();
        if (session == null || store == null) {
            LOG.error("{}: DataFetchSnapshot/DataStore unavailable (collect node did not initialize them)"
                + " — no data for topic {}", label(), spec.topic());
            return List.of();
        }
        return store.query(session, spec);
    }

    /**
     * Filter data items by stockCode, rejecting items that belong to a different stock.
     * Items with null/blank stockCode are allowed through (legacy data, no identity).
     * Logs a warning for each cross-stock item filtered out.
     */
    public static List<DataItem> filterByCode(List<DataItem> items, String code) {
        if (items == null || items.isEmpty()) return List.of();
        if (code == null) return items; // no filter possible
        return items.stream().filter(item -> {
            String sc = item.stockCode();
            if (sc == null || sc.isBlank()) return true; // legacy — let through
            boolean match = sc.equals(code);
            if (!match)
                LOG.warn("Cross-stock data filtered: item for {} in diagnosis of {}", sc, code);
            return match;
        }).toList();
    }

    /**
     * Prepend a stock identity anchor to the prompt context so the LLM knows
     * exactly which stock the data belongs to.
     */
    /**
     * 从 FlowContext 选 anchor — 有 StockIdentity 用增强版（含行业/板块/概念），
     * 否则退回 name+code 简版。消除 9 个 analyst 中同一三元表达式
     * {@code identity != null ? anchor(identity, info) : anchor(name, code)}。
     */
    public static String anchor(FlowContext ctx, String name, String code) {
        var identity = ctx.<com.jujin.harness.market.StockIdentity>getAs(DiagnosisKeys.STOCK_IDENTITY);
        var info = ctx.<com.jujin.harness.market.StockInfo>getAs(DiagnosisKeys.STOCK_INFO);
        return identity != null ? anchor(identity, info) : anchor(name, code);
    }

    public static String anchor(String name, String code) {
        if (name == null || name.isBlank()) return "";
        return "分析对象: " + name + (code != null ? "(" + code + ")" : "") + "\n\n";
    }

    /**
     * 增强版 anchor — 注入 StockInfo 分类元数据（行业/板块/概念）。
     *
     * <p>LLM 不仅知道分析的是哪只股票，还能直接获得行业归属、交易板块和概念标签，
     * 无需从非结构化新闻中推断。生成格式：
     * <pre>
     * 分析对象: 贵州茅台(600519)
     * 行业: 白酒 | 上交所主板 | 地区: 贵州
     * 概念: 国企改革, 大消费, MSCI概念
     * </pre>
     */
    public static String anchor(com.jujin.harness.market.StockIdentity identity,
                                   com.jujin.harness.market.StockInfo info) {
        if (identity == null || identity.name() == null || identity.name().isBlank()) return "";
        var sb = new StringBuilder("分析对象: ")
            .append(identity.name()).append("(").append(identity.code()).append(")");
        if (info != null) {
            boolean hasIndustry = info.industry() != null && !info.industry().isBlank();
            sb.append("\n行业: ").append(hasIndustry ? info.industry() : "未知");
            sb.append(" | ").append(info.board().label());
            if (!info.area().isBlank())
                sb.append(" | 地区: ").append(info.area());
            if (!info.conceptTags().isEmpty())
                sb.append("\n概念: ").append(String.join(", ", info.conceptTags()));
        }
        return sb.append("\n\n").toString();
    }
}
