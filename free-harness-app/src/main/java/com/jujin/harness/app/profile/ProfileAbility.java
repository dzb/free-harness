package com.jujin.harness.app.profile;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolReply;
import com.jujin.harness.market.TimeUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 投资画像能力 — 读取（{@code get_profile}）+ 对话式保存（{@code update_profile}）。
 *
 * <p>画像是账户/用户域的结构化偏好，不属于系统自检。此前只有只读工具、且未接入
 * chat 工具面：用户说“帮我设置投资画像”时模型只能把偏好写进长期记忆，而荐股路径
 * 检查的是 {@link UserProfileStore}，于是不断提示“您还没有设置投资画像”。现在由
 * {@code update_profile} 写入同一份存储，推荐/诊断风格读取的才是同一口径。
 *
 * <p>{@code update_profile} 只写本地用户偏好（无资金/无外部副作用），由本能力
 * 覆盖 {@link #autoAllow} 免去逐次审批；用户显式 DENY、只读模式与参数级规则仍优先。
 */
public final class ProfileAbility implements Ability {

    /** 画像取数口（{@link UserProfileStore} 是具体类，抽接口便于单测）。 */
    interface ProfileSource {
        Optional<Map<String, Object>> profile(String userId);
    }

    /** 画像写入/读取口（测试替身；生产由 {@link UserProfileStore} 适配）。 */
    interface ProfileSink {
        Optional<InvestorProfile> load(String userId);
        void save(InvestorProfile profile);
    }

    private final ProfileSource source;
    private final ProfileSink sink;

    @Inject
    public ProfileAbility(UserProfileStore profiles) {
        this(profiles == null ? null : id -> profiles.load(id).map(ProfileAbility::profileMap),
            profiles == null ? null : new ProfileSink() {
                @Override
                public Optional<InvestorProfile> load(String userId) {
                    return profiles.load(userId);
                }

                @Override
                public void save(InvestorProfile profile) {
                    profiles.save(profile);
                }
            });
    }

    ProfileAbility(ProfileSource source, ProfileSink sink) {
        this.source = source;
        this.sink = sink;
    }

    ProfileAbility(ProfileSource source) { this(source, null); }

    static ProfileAbility withSource(ProfileSource source) { return new ProfileAbility(source); }

    static ProfileAbility withSink(ProfileSource source, ProfileSink sink) {
        return new ProfileAbility(source, sink);
    }

    @Override public String id() { return "profile"; }

    @Override public String title() { return "投资画像"; }

    @Override
    public String whenToUse() {
        return "用户问「我的投资风格/风险偏好/持仓周期」时读取画像；用户明确要求设置/修改"
            + "风险承受、期限、风格、资金规模与单票上限时保存，不要只写进长期记忆。";
    }

    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        // 只放行本能力的画像写入；READONLY 模式与用户 DENY 在 ToolRuntime 先行裁决。
        return readOnly || "update_profile".equals(toolName);
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(
            ToolDef.builder("get_profile")
                .description("**用户问「我的投资风格/风险偏好/持仓周期」时用**（只读）：返回画像；"
                    + "没有画像时告诉用户可以直接说「帮我设置投资画像」，"
                    + "由 update_profile 保存——**不要**只写长期记忆冒充画像。")
                .readOnly().timeoutMs(5_000)
                .executor(args -> {
                    String userId = userId(run);
                    var p = source != null ? source.profile(userId) : Optional.<Map<String, Object>>empty();
                    if (p.isEmpty()) {
                        return "{\"state\":\"none\",\"hint\":\"尚未设置投资画像；可以按用户要求调用 "
                            + "update_profile 保存（需要用户明确给出风险、期限、风格、总资金、单票上限）\"}";
                    }
                    return JsonUtils.toJson(p.get());
                })
                .build(),
            ToolDef.builder("update_profile")
                .description("**用户明确要求设置/修改投资画像时用**（写入 UserProfileStore）："
                    + "保存风险承受、期限、风格、总资金、单票上限。五项必填，不得猜测；"
                    + "总资金单位万元，指可投资总资产（含现有持仓市值）。用户说「单票最多 1/3」时，"
                    + "用总资金×比例算出 max_single_position_wan；总资产不明确先问，不要填默认值。"
                    + "保存成功后用 get_profile 复核并告诉用户已生效。")
                .param("risk_tolerance", "风险承受：conservative/balanced/aggressive（或保守/稳健/进取）")
                .param("horizon", "投资期限：short_term/medium_term/long_term（或短期/中期/长期）")
                .param("style", "投资风格：value/growth/trend（或价值/成长/趋势）")
                .param("total_capital_wan", "number", true, "可投资总资产（万元，含现有持仓市值）")
                .param("max_single_position_wan", "number", true,
                    "单票最大仓位（万元，不得超过总资产）")
                .timeoutMs(5_000)
                .executor(args -> {
                    if (sink == null) return ToolReply.error("当前运行没有画像存储，无法保存");
                    String userId = userId(run);
                    String riskRaw = args.getString("risk_tolerance");
                    String horizonRaw = args.getString("horizon");
                    String styleRaw = args.getString("style");
                    BigDecimal total = decimalArg(args, "total_capital_wan");
                    BigDecimal maxPos = decimalArg(args, "max_single_position_wan");
                    if (isBlank(riskRaw) || isBlank(horizonRaw) || isBlank(styleRaw)
                        || total == null || maxPos == null) {
                        return ToolReply.error("画像五项必填：risk_tolerance、horizon、style、"
                            + "total_capital_wan、max_single_position_wan；缺失项请先问用户");
                    }
                    var risk = riskOf(riskRaw);
                    var horizon = horizonOf(horizonRaw);
                    var style = styleOf(styleRaw);
                    if (risk == null) return ToolReply.error("未知风险承受：" + riskRaw
                        + "（可用 conservative/balanced/aggressive 或保守/稳健/进取）");
                    if (horizon == null) return ToolReply.error("未知投资期限：" + horizonRaw
                        + "（可用 short_term/medium_term/long_term 或短期/中期/长期）");
                    if (style == null) return ToolReply.error("未知投资风格：" + styleRaw
                        + "（可用 value/growth/trend 或价值/成长/趋势）");

                    LocalDateTime now = TimeUtils.nowCnDateTime();
                    LocalDateTime createdAt = sink.load(userId)
                        .map(InvestorProfile::createdAt).filter(java.util.Objects::nonNull)
                        .orElse(now);
                    var profile = new InvestorProfile(userId, risk, horizon, style,
                        total, maxPos, createdAt, now);
                    if (!profile.isValid()) {
                        return ToolReply.error("画像参数无效：总资金与单票上限必须大于 0，"
                            + "且单票上限不得超过总资金");
                    }
                    sink.save(profile);
                    var out = new LinkedHashMap<String, Object>();
                    out.put("message", "投资画像已保存");
                    out.put("profile", profileMap(profile));
                    return ToolReply.ok(JsonUtils.toJson(out));
                })
                .build()
        );
    }

    private static String userId(Bindings run) {
        String userId = run != null ? run.get("userId", String.class) : null;
        return userId == null || userId.isBlank() ? "default" : userId;
    }

    /** 画像 → 精简字段（枚举给中文标签）。 */
    static Map<String, Object> profileMap(InvestorProfile p) {
        var m = new LinkedHashMap<String, Object>();
        m.put("style", p.style() != null ? p.style().name() : null);
        m.put("riskTolerance", p.riskTolerance() != null ? p.riskTolerance().label() : null);
        m.put("horizon", p.horizon() != null ? p.horizon().label() : null);
        m.put("totalCapitalWan", p.totalCapital());
        m.put("maxSinglePositionWan", p.maxSinglePosition());
        m.put("updatedAt", p.updatedAt() != null ? p.updatedAt().toString() : null);
        return m;
    }

    private static boolean isBlank(String s) { return s == null || s.isBlank(); }

    private static BigDecimal decimalArg(JsonObject args, String key) {
        BigDecimal value = args.getBigDecimal(key);
        if (value != null) return value;
        String raw = args.getString(key);
        if (raw == null || raw.isBlank()) return null;
        String cleaned = raw.replace(",", "").replace("万元", "").replace("万", "").strip();
        try {
            return new BigDecimal(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static InvestorProfile.RiskTolerance riskOf(String raw) {
        String s = norm(raw);
        return switch (s) {
            case "conservative", "保守", "保守型" -> InvestorProfile.RiskTolerance.CONSERVATIVE;
            case "balanced", "稳健", "稳健型", "均衡" -> InvestorProfile.RiskTolerance.BALANCED;
            case "aggressive", "进取", "进取型", "激进", "激进型" ->
                InvestorProfile.RiskTolerance.AGGRESSIVE;
            default -> null;
        };
    }

    private static InvestorProfile.InvestmentHorizon horizonOf(String raw) {
        String s = norm(raw);
        return switch (s) {
            case "short_term", "short", "短期", "1年以内", "<1年", "一年以内" ->
                InvestorProfile.InvestmentHorizon.SHORT_TERM;
            case "medium_term", "medium", "中期", "1_3年", "一到三年", "1~3年" ->
                InvestorProfile.InvestmentHorizon.MEDIUM_TERM;
            case "long_term", "long", "长期", "3年以上", "三年以上", ">3年" ->
                InvestorProfile.InvestmentHorizon.LONG_TERM;
            default -> null;
        };
    }

    private static InvestorProfile.InvestmentStyle styleOf(String raw) {
        String s = norm(raw);
        return switch (s) {
            case "value", "价值", "价值投资" -> InvestorProfile.InvestmentStyle.VALUE;
            case "growth", "成长", "成长投资", "garp" -> InvestorProfile.InvestmentStyle.GROWTH;
            case "trend", "趋势", "趋势投资", "动量" -> InvestorProfile.InvestmentStyle.TREND;
            default -> null;
        };
    }

    private static String norm(String raw) {
        return raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT)
            .replace("-", "_").replace(" ", "");
    }
}
