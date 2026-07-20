package com.jujin.agent.chat.handler;

import com.jujin.agent.chat.ChatAgent;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.util.UUID;

/**
 * SSE endpoint for conversational chat.
 * GET /api/chat?message=...&session=...
 */
public final class ChatHandler {

    private ChatHandler() {}

    public static final class ChatStream implements RouteHandler {
        private final ChatAgent agent;

        public ChatStream(@Inject ChatAgent agent) {
            this.agent = agent;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String message = ctx.queryParam("message").orElse("");
            String session = ctx.queryParam("session")
                .filter(s -> !s.isBlank())
                .orElse(UUID.randomUUID().toString().substring(0, 8));

            if (message.isBlank()) {
                ctx.sendJson(400, java.util.Map.of("error", "message required"));
                return;
            }

            try (var emitter = ctx.sse()) {
                emitter.send("{\"type\":\"session\",\"session\":\"" + session + "\"}");
                agent.handle(session, message, emitter);
            } catch (IOException ignored) {
                // Client disconnected
            }
        }
    }
}
