package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/** 附件上传路由（B4 拆分）。 */
public final class ChatAttachmentHandlers {

    private ChatAttachmentHandlers() {}

    /** POST /api/chat/attachment — 上传附件（base64 JSON；存 sessions/attachments/{userId}/）。 */
    public static final class UploadAttachment implements RouteHandler {
        private final ChatAgent chatAgent;
        public UploadAttachment(@Inject ChatAgent chatAgent) { this.chatAgent = chatAgent; }
        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String userId = (String) body.getOrDefault("userId", ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            try {
                var att = chatAgent.attachments().save(userId,
                    (String) body.get("name"), (String) body.get("mime"),
                    (String) body.get("base64"));
                ctx.sendJson(200, Map.of("attachmentId", att.id(), "name", att.name(),
                    "kind", att.kind(), "mime", att.mime(), "size", att.size()));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            }
        }
    }
}
