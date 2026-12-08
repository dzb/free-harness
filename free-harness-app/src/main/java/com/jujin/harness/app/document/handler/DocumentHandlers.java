package com.jujin.harness.app.document.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.harness.infra.document.DocumentChunkStore;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文档知识库 HTTP 面：列表 / 片段检索 / 文本入库 / 删除。
 *
 * <p>owner 用 userId；网页片段 owner=""（全局共享），附件/笔记按 userId 隔离。
 * 写方法受 CsrfFilter 保护，不经过 LLM。
 */
public final class DocumentHandlers {

    private DocumentHandlers() {}

    /** GET /api/documents?userId=&limit= — 知识库文档列表（全局网页 + 当前用户）。 */
    public static final class ListDocuments implements RouteHandler {
        private final DocumentChunkStore store;
        public ListDocuments(@Inject DocumentChunkStore store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            int limit = parseInt(ctx.queryParam("limit").orElse("30"), 30);
            var docs = store.documents(userId, limit);
            var stats = store.stats(userId);
            var out = new LinkedHashMap<String, Object>();
            out.put("userId", userId);
            out.put("documents", docs.stream().map(d -> {
                var m = new LinkedHashMap<String, Object>();
                m.put("docId", d.docId());
                m.put("source", d.source());
                m.put("title", d.title());
                if (d.url() != null && !d.url().isBlank()) m.put("url", d.url());
                m.put("owner", d.owner());
                if (d.sessionId() != null && !d.sessionId().isBlank()) m.put("sessionId", d.sessionId());
                m.put("chunks", d.chunks());
                m.put("updatedAt", d.updatedAt());
                return m;
            }).toList());
            out.put("stats", Map.of("documents", stats.documents(), "chunks", stats.chunks()));
            ctx.sendJson(200, out);
        }
    }

    /** GET /api/documents/search?q=&userId=&limit= — 片段级检索。 */
    public static final class SearchDocuments implements RouteHandler {
        private final DocumentChunkStore store;
        public SearchDocuments(@Inject DocumentChunkStore store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String q = ctx.queryParam("q").orElse("").strip();
            if (q.isBlank()) {
                ctx.sendJson(400, Map.of("error", "q is required"));
                return;
            }
            int limit = parseInt(ctx.queryParam("limit").orElse("8"), 8);
            var hits = store.search(q, limit, userId);
            ctx.sendJson(200, Map.of(
                "userId", userId,
                "query", q,
                "hits", hits.stream().map(h -> {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("chunkId", h.chunkId());
                    m.put("docId", h.docId());
                    m.put("source", h.source());
                    m.put("title", h.title());
                    if (h.url() != null && !h.url().isBlank()) m.put("url", h.url());
                    m.put("chunkIndex", h.chunkIndex());
                    m.put("chunks", h.chunks());
                    m.put("snippet", h.snippet());
                    if (h.ageDays() >= 0) m.put("ageDays", h.ageDays());
                    return m;
                }).toList()));
        }
    }

    /** POST /api/documents — 文本入库（title/content/url/docId 可选）。 */
    public static final class IngestDocument implements RouteHandler {
        private final DocumentChunkStore store;
        public IngestDocument(@Inject DocumentChunkStore store) { this.store = store; }
        @Override @SuppressWarnings("unchecked")
        public void handle(HttpExchange ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            String userId = body.get("userId") instanceof String s && !s.isBlank()
                ? s : ChatAgent.DEFAULT_USER_ID;
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            String title = body.get("title") instanceof String s ? s : "未命名文档";
            String url = body.get("url") instanceof String s ? s : "";
            String content = body.get("content") instanceof String s ? s : "";
            String docId = body.get("docId") instanceof String s ? s : null;
            if (content.isBlank()) {
                ctx.sendJson(400, Map.of("error", "content is required"));
                return;
            }
            var r = store.indexNote(userId, title, url, content, docId);
            if (r.docId() == null || r.chunks() == 0) {
                ctx.sendJson(400, Map.of("error",
                    "未入库（内容为空、超过上限、docId 非法或内容未变化）"));
                return;
            }
            ctx.sendJson(201, Map.of("userId", userId, "docId", r.docId(),
                "chunks", r.chunks()));
        }
    }

    /** DELETE /api/documents?docId=&userId= — 删除自己的文档片段。 */
    public static final class DeleteDocument implements RouteHandler {
        private final DocumentChunkStore store;
        public DeleteDocument(@Inject DocumentChunkStore store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String docId = ctx.queryParam("docId").orElse("");
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (docId.isBlank()) {
                ctx.sendJson(400, Map.of("error", "docId is required"));
                return;
            }
            boolean deleted = store.delete(docId, userId);
            if (!deleted) {
                ctx.sendJson(404, Map.of("error", "文档不存在或不属于当前用户"));
                return;
            }
            ctx.sendJson(200, Map.of("docId", docId, "deleted", true));
        }
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return Math.max(1, Integer.parseInt(raw.strip()));
        } catch (Exception e) {
            return fallback;
        }
    }
}
