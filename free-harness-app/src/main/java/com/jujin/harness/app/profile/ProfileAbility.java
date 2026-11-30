package com.jujin.harness.app.profile;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 投资画像（{@code get_profile}）— 从 ops 拆出的独立能力。
 *
 * <p>画像属账户/用户域，不属于系统自检。只读；没有画像时明确指向 /profile 设置页，
 * 不自己发起引导写流程。
 */
public final class ProfileAbility implements Ability {

    /** 画像取数口（{@link UserProfileStore} 是具体类，抽接口便于单测）。 */
    interface ProfileSource {
        Optional<Map<String, Object>> profile(String userId);
    }

    private final ProfileSource source;

    @Inject
    public ProfileAbility(UserProfileStore profiles) {
        this(profiles == null ? null : id -> profiles.load(id).map(ProfileAbility::profileMap));
    }

    ProfileAbility(ProfileSource source) { this.source = source; }

    static ProfileAbility withSource(ProfileSource source) { return new ProfileAbility(source); }

    @Override public String id() { return "profile"; }

    @Override public String title() { return "投资画像"; }

    @Override public String whenToUse() {
        return "用户问「我的投资风格/风险偏好/持仓周期」时读取画像；只读，不发起引导写流程。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("get_profile")
            .description("**用户问「我的投资风格/风险偏好/持仓周期」时用**（只读）：返回画像；"
                + "没有画像时明确说「未设置，建议到 /profile 设置」——**不要**自己发起画像引导写流程。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String userId = run != null ? run.get("userId", String.class) : null;
                if (userId == null || userId.isBlank()) userId = "default";
                var p = source != null ? source.profile(userId) : Optional.<Map<String, Object>>empty();
                if (p.isEmpty()) {
                    return "{\"state\":\"none\",\"hint\":\"尚未设置投资画像，建议到 /profile 设置"
                        + "（设置后才能得到个性化推荐）；我不会在这里发起画像引导流程\"}";
                }
                return JsonUtils.toJson(p.get());
            })
            .build());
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
}
