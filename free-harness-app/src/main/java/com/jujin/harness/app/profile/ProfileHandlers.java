package com.jujin.harness.app.profile;

import com.jujin.harness.market.DataUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/**
 * 画像相关的HTTP端点
 */
public final class ProfileHandlers {

    private ProfileHandlers() {}

    /** userId 来自任意 query/body，直接参与存储文件名拼接 — 入口强制白名单。 */
    private static boolean validUserId(HttpExchange ctx, String userId) throws Exception {
        if (DataUtils.isSafeId(userId)) return true;
        ctx.sendJson(400, Map.of("error", "userId must match [A-Za-z0-9._-]{1,64}"));
        return false;
    }

    /**
     * 获取用户画像 GET /api/profile
     */
    public static final class GetProfile implements RouteHandler {
        private final UserProfileStore store;

        public GetProfile(@Inject UserProfileStore store) {
            this.store = store;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse("default");
            if (!validUserId(ctx, userId)) return;

            var profile = store.load(userId);
            if (profile.isEmpty()) {
                ctx.sendJson(404, Map.of("error", "Profile not found"));
                return;
            }

            ctx.sendJson(200, profile.get());
        }
    }

    /**
     * 保存用户画像 PUT /api/profile
     */
    public static final class PutProfile implements RouteHandler {
        private final UserProfileStore store;

        public PutProfile(@Inject UserProfileStore store) {
            this.store = store;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);

            String userId = (String) body.get("userId");
            if (userId == null || userId.isBlank()) {
                ctx.sendJson(400, Map.of("error", "userId is required"));
                return;
            }
            if (!validUserId(ctx, userId)) return;

            var parsed = parseProfile(userId, body);
            if (parsed.error() != null) {
                ctx.sendJson(400, Map.of("error", parsed.error()));
                return;
            }
            InvestorProfile profile = parsed.profile();
            if (!profile.isValid()) {
                ctx.sendJson(400, Map.of("error",
                    "invalid profile: maxSinglePosition 不得为空/为零，且不得超过 totalCapital"));
                return;
            }
            store.save(profile);
            ctx.sendJson(200, profile);
        }

        private record Parsed(InvestorProfile profile, String error) {}

        /** body → InvestorProfile。字段缺失时用默认画像补，枚举按名称严格匹配（不接受静默降级）。 */
        private static Parsed parseProfile(String userId, Map<String, Object> body) {
            InvestorProfile def = InvestorProfile.createDefault(userId);
            var now = com.jujin.harness.market.TimeUtils.nowCnDateTime();

            InvestorProfile.RiskTolerance risk;
            InvestorProfile.InvestmentHorizon horizon;
            InvestorProfile.InvestmentStyle style;
            try {
                risk = enumOf(InvestorProfile.RiskTolerance.class,
                    body.get("riskTolerance"), def.riskTolerance());
                horizon = enumOf(InvestorProfile.InvestmentHorizon.class,
                    body.get("horizon"), def.horizon());
                style = enumOf(InvestorProfile.InvestmentStyle.class,
                    body.get("style"), def.style());
            } catch (IllegalArgumentException e) {
                return new Parsed(null, e.getMessage());
            }

            java.math.BigDecimal capital = decimalOf(body.get("totalCapital"), def.totalCapital());
            java.math.BigDecimal maxPos = decimalOf(body.get("maxSinglePosition"), def.maxSinglePosition());

            // 已存在的画像保留原 createdAt（PUT 是更新语义）
            var createdAt = com.jujin.harness.market.TimeUtils.nowCnDateTime();
            return new Parsed(new InvestorProfile(userId, risk, horizon, style,
                capital, maxPos, createdAt, now), null);
        }

        private static <E extends Enum<E>> E enumOf(Class<E> type, Object raw, E fallback) {
            if (raw == null) return fallback;
            String s = String.valueOf(raw).strip();
            if (s.isEmpty()) return fallback;
            try {
                return Enum.valueOf(type, s.toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("invalid " + type.getSimpleName() + ": " + s
                    + "（可选: " + java.util.Arrays.toString(type.getEnumConstants()) + "）");
            }
        }

        private static java.math.BigDecimal decimalOf(Object raw, java.math.BigDecimal fallback) {
            if (raw == null) return fallback;
            try {
                return new java.math.BigDecimal(String.valueOf(raw).strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("invalid number: " + raw);
            }
        }
    }

    /**
     * 开始画像引导 POST /api/profile/guidance/start
     */
    public static final class StartGuidance implements RouteHandler {
        private final ProfileGuidanceAgent agent;

        public StartGuidance(@Inject ProfileGuidanceAgent agent) {
            this.agent = agent;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String userId = (String) body.getOrDefault("userId", "default");
            if (!validUserId(ctx, userId)) return;

            var response = agent.startGuidance(userId);
            ctx.sendJson(200, serializeResponse(response));
        }
    }

    /**
     * 处理引导回答 POST /api/profile/guidance/answer
     */
    public static final class AnswerGuidance implements RouteHandler {
        private final ProfileGuidanceAgent agent;

        public AnswerGuidance(@Inject ProfileGuidanceAgent agent) {
            this.agent = agent;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String userId = (String) body.getOrDefault("userId", "default");
            if (!validUserId(ctx, userId)) return;
            String answer = (String) body.get("answer");

            if (answer == null || answer.isBlank()) {
                ctx.sendJson(400, Map.of("error", "answer is required"));
                return;
            }

            var response = agent.handleAnswer(userId, answer);
            ctx.sendJson(200, serializeResponse(response));
        }
    }

    /**
     * 确认并保存画像 POST /api/profile/guidance/confirm
     */
    public static final class ConfirmProfile implements RouteHandler {
        private final ProfileGuidanceAgent agent;

        public ConfirmProfile(@Inject ProfileGuidanceAgent agent) {
            this.agent = agent;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String userId = (String) body.getOrDefault("userId", "default");
            if (!validUserId(ctx, userId)) return;

            var response = agent.confirmProfile(userId);
            ctx.sendJson(200, serializeResponse(response));
        }
    }

    /**
     * 序列化GuidanceResponse为JSON可序列化对象
     */
    private static Map<String, Object> serializeResponse(ProfileGuidanceAgent.GuidanceResponse response) {
        return switch (response) {
            case ProfileGuidanceAgent.GuidanceResponse.Question q -> Map.of(
                "type", "QUESTION",
                "step", q.step().name(),
                "question", q.question(),
                "options", q.options(),
                "progress", q.progress()
            );
            case ProfileGuidanceAgent.GuidanceResponse.InputRequired input -> Map.of(
                "type", "INPUT_REQUIRED",
                "step", input.step().name(),
                "question", input.question(),
                "placeholder", input.placeholder(),
                "progress", input.progress()
            );
            case ProfileGuidanceAgent.GuidanceResponse.Clarification c -> Map.of(
                "type", "CLARIFICATION",
                "message", c.message()
            );
            case ProfileGuidanceAgent.GuidanceResponse.Confirmation c -> Map.of(
                "type", "CONFIRMATION",
                "profile", c.profile(),
                "progress", c.progress()
            );
            case ProfileGuidanceAgent.GuidanceResponse.Complete c -> Map.of(
                "type", "COMPLETE",
                "profile", c.profile()
            );
            case ProfileGuidanceAgent.GuidanceResponse.ExistingProfile e -> Map.of(
                "type", "EXISTING_PROFILE",
                "profile", e.profile()
            );
            case ProfileGuidanceAgent.GuidanceResponse.Error e -> Map.of(
                "type", "ERROR",
                "message", e.message()
            );
        };
    }
}
