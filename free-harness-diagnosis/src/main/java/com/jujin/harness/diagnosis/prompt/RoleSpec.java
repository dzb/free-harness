package com.jujin.harness.diagnosis.prompt;
import com.jujin.harness.diagnosis.role.RoleCatalog;


/**
 * 角色行为面 — identity 渲染与 prompt 组装头的唯一入口
 * （2026-11-17 设计：此前 21 处身份句散落 12 文件、5 种写法——
 * {@code You are a %s xxx analyst} / {@code You are an A-share xxx} /
 * {@code 你是xxx} / PM 的 {@code You are the %s for %s stocks} /
 * 研究总监的 {@code You are the %s (研究总监) covering %s}）。
 *
 * <h2>与 RoleCatalog 的分层（不重复定义）</h2>
 * {@code RoleCatalog.Role} 是数据（id/identity/显示名/职责/类别/权限）；
 * 本类是行为（把 identity 渲染成 prompt 头 + 组装 system prompt）。
 * {@link #role()} 是引用，不是副本——identity 仍只有 RoleCatalog 一份。
 *
 * <h2>句式统一（刻意的字节变更，之后稳定）</h2>
 * 身份句统一为 {@code You are a/an {IDENTITY} covering {market} stocks.}：
 * 身份句的唯一职责是"你是谁"，风格差异（momentum/value/GARP 分支、专长侧重）
 * 属于正文内容，由各 persona 的 body 承担。{@link #TEMPLATE} 必须含
 * {@code %s} identity 与 {@code %s} market 两个占位（RoleSpecTest 钉住）。
 */
public record RoleSpec(RoleCatalog.Role role, String template) {

    /** 身份句模板：identity + market。 */
    public static final String TEMPLATE = "You are %s %s covering %s stocks.";

    /**
     * 渲染身份句（唯一入口——禁止各 persona 手写 "You are a ..."）。
     *
     * @param marketLabel 市场标签（"A-share" 等，来自 {@link MarketLabels}）
     */
    public String opening(String marketLabel) {
        return TEMPLATE.formatted(articleFor(role.identity()), role.identity(), marketLabel);
    }

    /** 渲染身份句（自动取 CN 市场标签——多数消费方无需传参）。 */
    public String opening() {
        return opening(MarketLabels.marketLabel(com.jujin.harness.market.Market.CN));
    }

    /**
     * 组装完整 system prompt：身份句 + 正文 + 共享纪律段。
     *
     * <p>纪律段顺序固定（论证纪律 → 数据免疫）——前缀稳定性：同一 role 的
     * 共享段字节恒定，正文变化不影响可缓存前缀。
     *
     * @param body 角色领域正文（必答项/框架/输出契约）
     */
    public String systemPrompt(String body) {
        return opening()
            + "\n\n" + body
            + "\n" + StyleDirectives.argumentDiscipline()
            + "\n" + StyleDirectives.dataImmunity();
    }

    /** 首字母元音判断（英文冠词 a/an）——identity 均为英文常量，实现保持极简。 */
    private static String articleFor(String identity) {
        if (identity == null || identity.isBlank()) return "a";
        char c = Character.toLowerCase(identity.charAt(0));
        return "aeiou".indexOf(c) >= 0 ? "an" : "a";
    }

    // ═══════════════════════════════════════════════════════════════
    // 角色 spec 全集 —— 按 id 索引（与 RoleCatalog.ALL 一一对应）
    // ═══════════════════════════════════════════════════════════════

    private static final java.util.Map<String, RoleSpec> BY_ID = build();

    private static java.util.Map<String, RoleSpec> build() {
        var m = new java.util.LinkedHashMap<String, RoleSpec>();
        for (var r : RoleCatalog.ALL) m.put(r.id(), new RoleSpec(r, TEMPLATE));
        return java.util.Collections.unmodifiableMap(m);
    }

    /** 按角色 id 取 spec；未注册返回 null。 */
    public static RoleSpec of(String id) {
        return BY_ID.get(id);
    }

    /** 全部 spec（与 RoleCatalog.ALL 同序同量）。 */
    public static java.util.Collection<RoleSpec> all() {
        return BY_ID.values();
    }

    // ═══════════════════════════════════════════════════════════════
    // 非角色 LLM 身份（辩论/裁判——有身份但无"角色目录"条目）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 非角色 LLM 的身份句（2026-11-17 治理）：辩论双方/中立裁判/复核员这类
     * 调用需要 identity 但不对应诊断角色（无节点产出契约/无 ask 路由）。
     * 集中在此避免散落——{@link #openingOf(String, String)} 是它们唯一入口。
     */
    public static final String ID_DEBATE_BULL = "bull advocate";
    public static final String ID_DEBATE_BEAR = "bear advocate";
    public static final String ID_NEUTRAL_REFEREE = "neutral debate referee";
    public static final String ID_REVIEWER = "agent-loop reviewer";

    /** 任意 identity 的身份句（非角色调用用；角色调用走 {@link #of(String)}）。 */
    public static String openingOf(String identity, String marketLabel) {
        return TEMPLATE.formatted(articleFor(identity), identity, marketLabel);
    }

    /** 中文身份句（复盘/心跳等中文 prompt 用）。 */
    public static String openingZh(String zhIdentity) {
        return "你是" + zhIdentity + "。";
    }
}
