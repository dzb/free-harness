package com.jujin.harness.profile;

import com.jujin.harness.data.DataUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/**
 * 画像相关的HTTP端点
 */
public final class ProfileHandlers {

    private ProfileHandlers() {}

    /** userId 来自任意 query/body，直接参与存储文件名拼接 — 入口强制白名单。 */
    private static boolean validUserId(HttpContext ctx, String userId) throws Exception {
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
        public void handle(HttpContext ctx) throws Exception {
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
        public void handle(HttpContext ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);

            // 简单验证（实际应该用完整的反序列化）
            String userId = (String) body.get("userId");
            if (userId == null || userId.isBlank()) {
                ctx.sendJson(400, Map.of("error", "userId is required"));
                return;
            }
            if (!validUserId(ctx, userId)) return;

            // TODO: 完整的InvestorProfile反序列化
            ctx.sendJson(200, Map.of("success", true));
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
        public void handle(HttpContext ctx) throws Exception {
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
        public void handle(HttpContext ctx) throws Exception {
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
        public void handle(HttpContext ctx) throws Exception {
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
