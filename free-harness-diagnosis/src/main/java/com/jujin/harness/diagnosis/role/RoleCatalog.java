package com.jujin.harness.diagnosis.role;

import java.util.List;
import java.util.Map;

/**
 * 诊断角色目录 — 角色 id / 身份 / 职责 / 权限的**唯一 id 真源**
 * （2026-11-17 整体设计：此前同一角色有四套 id——节点 {@code market}、
 * TaskHandler {@code analyst:market}、Ability {@code analyst-market}、
 * ask 参数 {@code market}，外加 ~90 处硬编码字面量散落 10 文件）。
 *
 * <h2>命名规则（成文）</h2>
 * <ul>
 *   <li><b>一个 id 三个派生</b>：DAG 节点 id = Ability id = ask_analyst 参数 =
 *       ctx 键前缀（{@code id_summary}）；TaskHandler 绑定键 = {@code @id}。</li>
 *   <li><b>类别前缀只给多成员类别</b>：{@code analyst_*}（7）、{@code debate_*}
 *       （8）、{@code risk_*}（2）；单成员角色与流程节点用裸名（{@code pm}/
 *       {@code manager}/{@code observer}/…）——前缀是为同类别内辨识，单成员加
 *       前缀是纯噪声。</li>
 *   <li><b>角色目录 ≠ 流程节点目录</b>：{@code collect}/{@code quality_gate}/
 *       {@code completeness}/{@code fork}/{@code join}/{@code mode_gate_*} 是流程
 *       动作，无角色身份，不进角色表（但常量在此，供图校验引用）。</li>
 * </ul>
 *
 * <h2>{@code market → technical} 语义修正</h2>
 * 原 id {@code market} 在金融语境天然指"大盘/行情"，实际职责是技术面分析
 * （MA/MACD/RSI/量价）——{@code analyst_technical} 精确，类名同步
 * {@code AnalystTechnical}。
 *
 * <h2>历史兼容</h2>
 * {@link #normalizeLegacy(String)} 把旧 id（{@code role_market}/{@code market}/
 * {@code analyst-market}/…）归一为新 id，由记忆与账本读侧消费——写入侧只产新 id。
 */
public final class RoleCatalog {

    private RoleCatalog() {}

    // ═══════════════════════════════════════════════════════════════
    // 角色 id 常量（唯一真源）
    // ═══════════════════════════════════════════════════════════════

    public static final String ID_TECHNICAL = "analyst_technical";
    public static final String ID_FUNDAMENTALS = "analyst_fundamentals";
    public static final String ID_SENTIMENT = "analyst_sentiment";
    public static final String ID_NEWS = "analyst_news";
    public static final String ID_POLICY = "analyst_policy";
    public static final String ID_LOCKUP = "analyst_lockup";
    public static final String ID_HOT_MONEY = "analyst_hot_money";

    public static final String ID_MANAGER = "manager";
    public static final String ID_ASSUMPTIONS = "assumptions";
    public static final String ID_OBSERVER = "observer";
    public static final String ID_CATALYST = "catalyst";
    public static final String ID_PLAN = "plan";
    public static final String ID_TRADER = "trader";
    public static final String ID_PM = "pm";

    // ── 流程节点 id（无角色身份；供 PipelineContract / 图校验引用）──
    public static final String NODE_COLLECT = "collect";
    public static final String NODE_QUALITY_GATE = "quality_gate";
    public static final String NODE_COMPLETENESS = "completeness";
    public static final String NODE_NEUTRAL_DEBATE = "neutral_debate";

    // ── prompt 拼接用身份常量（前缀稳定性：常量不变则 prompt 字节不变）──
    public static final String IDENTITY_MANAGER = "CHIEF RESEARCH DIRECTOR";
    public static final String IDENTITY_PM = "Portfolio Manager";

    // ═══════════════════════════════════════════════════════════════
    // 类别与权限
    // ═══════════════════════════════════════════════════════════════

    /** 角色类别（分组展示与校验用；不进 id 前缀——见命名规则）。 */
    public enum Category {
        ANALYST, SYNTHESIS, DECISION, SUPPORT
    }

    public enum Right {
        ANALYST("只读取证 + 接收质询"),
        INQUIRY_SYNTHESIS("质询权 + 综合职责，无决策权"),
        PURE_REASONING("纯推理（无工具）"),
        DECISION("唯一决策权（无工具）");

        private final String text;
        Right(String text) { this.text = text; }
        public String text() { return text; }
    }

    /**
     * @param id          唯一 id（DAG 节点 / Ability / ask 参数 / ctx 键前缀）
     * @param identity    prompt 英文身份
     * @param displayName 中文显示名（SSE label 仍由 NODE_LABELS 提供，此列供目录展示）
     * @param duty        职责一句话
     */
    public record Role(String id, String identity, String displayName, String duty,
                       Category category, Right right) {}

    private static final List<Role> ANALYSTS = List.of(
        new Role(ID_TECHNICAL, "Technical Analyst", "技术面分析师",
            "量价/趋势/多周期一致性技术证据", Category.ANALYST, Right.ANALYST),
        new Role(ID_FUNDAMENTALS, "Fundamental Analyst", "基本面分析师",
            "财务/估值/盈利质量证据", Category.ANALYST, Right.ANALYST),
        new Role(ID_SENTIMENT, "Sentiment Analyst", "情绪分析师",
            "情绪与事实背离、极端情绪判定", Category.ANALYST, Right.ANALYST),
        new Role(ID_NEWS, "News Analyst", "新闻分析师",
            "事件核验、price-in 程度判定", Category.ANALYST, Right.ANALYST),
        new Role(ID_POLICY, "Policy Analyst", "政策分析师",
            "政策传导链与反向风险", Category.ANALYST, Right.ANALYST),
        new Role(ID_LOCKUP, "Lockup Analyst", "解禁分析师",
            "解禁/减持/可交换债供给面", Category.ANALYST, Right.ANALYST),
        new Role(ID_HOT_MONEY, "Hot Money Analyst", "游资分析师",
            "主力资金/席位行为/炒作阶段", Category.ANALYST, Right.ANALYST));

    private static final List<Role> CORE = List.of(
        new Role(ID_MANAGER, IDENTITY_MANAGER, "研究总监",
            "综合 7 报告立论点、裁决矛盾（ask_analyst ≤3）", Category.SYNTHESIS,
            Right.INQUIRY_SYNTHESIS),
        new Role(ID_ASSUMPTIONS, "Assumption Extractor", "假设评估",
            "提取可证伪假设与失效阈值", Category.SUPPORT, Right.PURE_REASONING),
        new Role(ID_OBSERVER, "Bias Hunter", "观察员",
            "独立挑思维盲区与证伪视角", Category.SUPPORT, Right.PURE_REASONING),
        new Role(ID_CATALYST, "Catalyst Hunter", "催化事件探测",
            "未来 1-6 月催化事件与时间窗", Category.SUPPORT, Right.PURE_REASONING),
        new Role(ID_PLAN, "Planning Specialist", "投资计划",
            "入场/加仓/止损/目标价位", Category.SUPPORT, Right.PURE_REASONING),
        new Role(ID_TRADER, "Trading Specialist", "交易方案",
            "仓位节奏/分批/风控执行", Category.SUPPORT, Right.PURE_REASONING),
        new Role(ID_PM, IDENTITY_PM, "投资决策负责人",
            "唯一决策者：五档裁决 + 置信度 + 失效条件", Category.DECISION, Right.DECISION));

    /** 角色全集（分析师 7 + 核心 7）——增删角色 = 改常量 + 本表 + RoleCatalogTest。 */
    public static final List<Role> ALL = concat(ANALYSTS, CORE);

    private static List<Role> concat(List<Role> a, List<Role> b) {
        var out = new java.util.ArrayList<Role>(a.size() + b.size());
        out.addAll(a);
        out.addAll(b);
        return List.copyOf(out);
    }

    public static List<Role> analysts() { return ANALYSTS; }

    public static List<Role> byCategory(Category c) {
        return ALL.stream().filter(r -> r.category() == c).toList();
    }

    /** 按 id 查；未注册返回 null。 */
    public static Role byId(String id) {
        if (id == null) return null;
        return ALL.stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
    }

    // ═══════════════════════════════════════════════════════════════
    // 历史 id 别名（读侧归一，写侧只产出新 id）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 旧 id → 新 id 归一表。消费方：DiagnosisMemory（复盘记忆 reports.role）、
     * JsonlDiagnosisStore（账本反序列化）。
     *
     * <p>覆盖三代历史形态：{@code role_market}（2026-11 前）/ {@code market}
     * （去 role_ 前缀后、加类别前缀前）/ {@code analyst-market}（Ability 连字符形态）。
     */
    private static final Map<String, String> ALIASES = buildAliases();

    private static Map<String, String> buildAliases() {
        var m = new java.util.LinkedHashMap<String, String>();
        alias(m, ID_TECHNICAL, "role_market", "market", "analyst-market");
        alias(m, ID_FUNDAMENTALS, "role_fundamentals", "fundamentals", "analyst-fundamentals");
        alias(m, ID_SENTIMENT, "role_sentiment", "sentiment", "analyst-sentiment");
        alias(m, ID_NEWS, "role_news", "news", "analyst-news");
        alias(m, ID_POLICY, "role_policy", "policy", "analyst-policy");
        alias(m, ID_LOCKUP, "role_lockup", "lockup", "analyst-lockup");
        alias(m, ID_HOT_MONEY, "role_hot_money", "hot_money", "analyst-hot-money");
        for (int r = 0; r < 4; r++) {
            alias(m, "debate_bull_" + r, "bull_" + r);
            alias(m, "debate_bear_" + r, "bear_" + r);
        }
        return java.util.Collections.unmodifiableMap(m);
    }

    private static void alias(Map<String, String> m, String canonical, String... olds) {
        for (String old : olds) m.put(old, canonical);
    }

    /** 旧 id → 新 id；未命中返回原值（新 id 与无关值原样透传）。 */
    public static String normalizeLegacy(String id) {
        if (id == null) return null;
        return ALIASES.getOrDefault(id, id);
    }

    /** 只读别名表（测试与迁移工具用）。 */
    public static Map<String, String> aliases() {
        return ALIASES;
    }
}
