package com.jujin.agent.app;

import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

/** Route handlers for user profile management. */
public final class ProfileHandlers {

    private ProfileHandlers() {}

    public static final class GetProfile implements RouteHandler {
        private final ProfileStore store;
        public GetProfile(@Inject ProfileStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(200, store.load());
        }
    }

    public static final class PutProfile implements RouteHandler {
        private final ProfileStore store;
        public PutProfile(@Inject ProfileStore store) { this.store = store; }
        @SuppressWarnings("unchecked")
        @Override public void handle(HttpContext ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            store.save(body);
            ctx.sendJson(200, store.load());
        }
    }
}
