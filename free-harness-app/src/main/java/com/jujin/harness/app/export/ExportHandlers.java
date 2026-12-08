package com.jujin.harness.app.export;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatMessage;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.chat.MessageBlock;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 数据导出面 — 对话/诊断/组合/最近回测，输出附件下载。
 *
 * <p>所有端点走 {@link AdminAuth#require}（loopback 或 admin token）；文件名固定 ASCII，
 * 内容 UTF-8。CSV 带 BOM，Excel 直接打开中文不乱码；单元格做公式注入转义。
 */
public final class ExportHandlers {

    private ExportHandlers() {}

    /** GET /api/export/chat?sessionId=&userId=&accountId=&format=md|json */
    public static final class ChatExport implements RouteHandler {
        private final ChatAgent chatAgent;
        private final AdminAuth admin;
        public ChatExport(@Inject ChatAgent chatAgent, @Inject AdminAuth admin) {
            this.chatAgent = chatAgent;
            this.admin = admin;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            String userId = ctx.queryParam("userId").orElse(ChatAgent.DEFAULT_USER_ID);
            String account = ctx.queryParam("accountId").orElse(ChatSessionStore.DEFAULT_ACCOUNT);
            String sessionId = ctx.queryParam("sessionId").orElse("");
            String format = ctx.queryParam("format").orElse("md").strip().toLowerCase();
            if (!HandlerSupport.requireSafeId(ctx, userId, "userId")) return;
            if (!HandlerSupport.requireSafeId(ctx, account, "accountId")) return;
            if (sessionId.isBlank()) sessionId = chatAgent.currentSession(userId, account);
            if (sessionId == null || sessionId.isBlank()) {
                ctx.sendJson(404, Map.of("error", "当前账户没有会话"));
                return;
            }
            if (!HandlerSupport.requireSafeId(ctx, sessionId, "sessionId")) return;
            String owner = chatAgent.sessionOwner(sessionId);
            if (owner != null && !owner.equals(userId)) {
                ctx.sendJson(404, Map.of("error", "会话不存在或不属于当前用户"));
                return;
            }
            if (!account.equals(chatAgent.sessionAccount(sessionId))) {
                ctx.sendJson(404, Map.of("error", "会话不属于当前账户"));
                return;
            }
            List<ChatMessage> messages = chatAgent.messages(sessionId);
            if ("json".equals(format)) {
                download(ctx, "chat-" + sessionId + ".json", "application/json; charset=utf-8",
                    JsonUtils.toJson(chatJson(sessionId, userId, account, messages)));
            } else if ("md".equals(format) || "markdown".equals(format)) {
                download(ctx, "chat-" + sessionId + ".md", "text/markdown; charset=utf-8",
                    chatMarkdown(sessionId, userId, account, messages));
            } else {
                ctx.sendJson(400, Map.of("error", "format 只支持 md|json"));
            }
        }
    }

    /** GET /api/export/diagnosis?code=&style=&limit=&scope=&format=csv|json */
    public static final class DiagnosisExport implements RouteHandler {
        private final JsonlDiagnosisStore store;
        private final AdminAuth admin;
        public DiagnosisExport(@Inject JsonlDiagnosisStore store, @Inject AdminAuth admin) {
            this.store = store;
            this.admin = admin;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            String code = ctx.queryParam("code").orElse("").strip();
            if (!code.matches("\\d{6}")) {
                ctx.sendJson(400, Map.of("error", "code 必须是 6 位 A 股代码"));
                return;
            }
            String style = ctx.queryParam("style").orElse("value");
            if (!style.matches("[A-Za-z0-9_-]{1,32}")) {
                ctx.sendJson(400, Map.of("error", "style 非法"));
                return;
            }
            int limit = parseInt(ctx.queryParam("limit").orElse("50"), 50, 1, 500);
            boolean all = "all".equalsIgnoreCase(ctx.queryParam("scope").orElse("formal"));
            String format = ctx.queryParam("format").orElse("csv").strip().toLowerCase();
            var scope = all ? JsonlDiagnosisStore.DiagnosisScope.ALL
                : JsonlDiagnosisStore.DiagnosisScope.FORMAL;
            var history = store.loadRecent(code, Market.CN, style, limit, scope);
            if ("json".equals(format)) {
                download(ctx, "diagnosis-" + code + ".json", "application/json; charset=utf-8",
                    JsonUtils.toJson(Map.of("code", code, "style", style,
                        "scope", all ? "all" : "formal", "exportedAt", Instant.now().toString(),
                        "history", history)));
            } else if ("csv".equals(format)) {
                download(ctx, "diagnosis-" + code + ".csv", "text/csv; charset=utf-8",
                    csv(history));
            } else {
                ctx.sendJson(400, Map.of("error", "format 只支持 csv|json"));
            }
        }
    }

    /** GET /api/export/portfolio?account=&format=csv|json */
    public static final class PortfolioExport implements RouteHandler {
        private final AccountStore accounts;
        private final AdminAuth admin;
        public PortfolioExport(@Inject AccountStore accounts, @Inject AdminAuth admin) {
            this.accounts = accounts;
            this.admin = admin;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            String account = ctx.queryParam("account").orElse(AccountStore.DEFAULT_ID);
            if (!DataUtils.isSafeId(account)) {
                ctx.sendJson(400, Map.of("error", "account 非法"));
                return;
            }
            if (accounts.account(account) == null) {
                ctx.sendJson(404, Map.of("error", "账户不存在: " + account));
                return;
            }
            String format = ctx.queryParam("format").orElse("csv").strip().toLowerCase();
            var holdings = accounts.holdings(account);
            var trades = accounts.trades(account, 500);
            BigDecimal cash = accounts.cashOf(account);
            if ("json".equals(format)) {
                download(ctx, "portfolio-" + account + ".json", "application/json; charset=utf-8",
                    JsonUtils.toJson(Map.of("account", account, "cash", cash.toPlainString(),
                        "exportedAt", Instant.now().toString(),
                        "holdings", holdings, "trades", trades)));
                return;
            }
            if (!"csv".equals(format)) {
                ctx.sendJson(400, Map.of("error", "format 只支持 csv|json"));
                return;
            }
            var sb = new StringBuilder();
            sb.append("type,id,date,code,name,shares,costBasis,price,fee,decision,position,reason,researchDecision\n");
            for (var h : holdings) {
                sb.append("holding,").append(h.id()).append(",,")
                    .append(csvCell(h.code())).append(',').append(csvCell(h.name())).append(',')
                    .append(h.shares()).append(',').append(h.costBasis().toPlainString())
                    .append(",,,,,,\n");
            }
            for (var t : trades) {
                sb.append("trade,,").append(csvCell(t.date())).append(',')
                    .append(csvCell(t.code())).append(',').append(csvCell(t.name())).append(',')
                    .append(t.shares()).append(",,").append(t.price().toPlainString()).append(',')
                    .append(t.fee().toPlainString()).append(',').append(csvCell(t.decision())).append(',')
                    .append(t.position()).append(',').append(csvCell(t.reason())).append(',')
                    .append(csvCell(t.researchDecision())).append('\n');
            }
            download(ctx, "portfolio-" + account + ".csv", "text/csv; charset=utf-8",
                "\uFEFF" + sb);
        }
    }

    /** GET /api/export/backtest?format=json|csv — 最近一份回测结果。 */
    public static final class BacktestExport implements RouteHandler {
        private final AdminAuth admin;
        public BacktestExport(@Inject AdminAuth admin) { this.admin = admin; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            Path latest = latestBacktest();
            if (latest == null) {
                ctx.sendJson(404, Map.of("error", "没有回测结果"));
                return;
            }
            String format = ctx.queryParam("format").orElse("json").strip().toLowerCase();
            String raw = Files.readString(latest, StandardCharsets.UTF_8);
            if ("json".equals(format)) {
                download(ctx, "backtest-latest.json", "application/json; charset=utf-8", raw);
                return;
            }
            if (!"csv".equals(format)) {
                ctx.sendJson(400, Map.of("error", "format 只支持 json|csv"));
                return;
            }
            var root = JsonUtils.parseObject(raw);
            var arr = root != null ? root.getArray("records") : null;
            if (arr == null || arr.size() == 0) {
                ctx.sendJson(404, Map.of("error", "回测结果没有逐日记录"));
                return;
            }
            var rows = new ArrayList<Map<String, Object>>();
            var keys = new LinkedHashSet<String>();
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                if (o == null) continue;
                var m = o.toMap();
                rows.add(m);
                keys.addAll(m.keySet());
            }
            var sb = new StringBuilder("\uFEFF");
            sb.append(String.join(",", keys)).append('\n');
            for (var m : rows) {
                boolean first = true;
                for (String k : keys) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append(csvCell(value(m.get(k))));
                }
                sb.append('\n');
            }
            download(ctx, "backtest-latest.csv", "text/csv; charset=utf-8", sb.toString());
        }
    }

    // ── 序列化 ─────────────────────────────────────────────

    private static Map<String, Object> chatJson(String sessionId, String userId, String account,
                                                List<ChatMessage> messages) {
        var out = new LinkedHashMap<String, Object>();
        out.put("sessionId", sessionId);
        out.put("userId", userId);
        out.put("accountId", account);
        out.put("exportedAt", Instant.now().toString());
        var rows = new ArrayList<Map<String, Object>>();
        for (ChatMessage m : messages) {
            var row = new LinkedHashMap<String, Object>();
            row.put("role", m.role().name().toLowerCase());
            row.put("content", m.content());
            row.put("timestamp", m.timestamp() != null ? m.timestamp().toString() : null);
            if (m.hasBlocks()) row.put("blocks", blocksJson(m.blocks()));
            rows.add(row);
        }
        out.put("messages", rows);
        return out;
    }

    private static List<Map<String, Object>> blocksJson(List<MessageBlock> blocks) {
        var out = new ArrayList<Map<String, Object>>();
        for (MessageBlock b : blocks) {
            var m = new LinkedHashMap<String, Object>();
            m.put("type", b.type());
            switch (b) {
                case MessageBlock.Text t -> m.put("text", t.text());
                case MessageBlock.Thinking th -> {
                    m.put("thinking", th.thinking());
                    m.put("signature", th.signature());
                }
                case MessageBlock.ToolUse u -> {
                    m.put("toolCallId", u.toolCallId());
                    m.put("name", u.name());
                    m.put("argsSummary", u.argsSummary());
                }
                case MessageBlock.ToolResult r -> {
                    m.put("toolCallId", r.toolCallId());
                    m.put("name", r.name());
                    m.put("summary", r.summary());
                    m.put("detailRef", r.detailRef());
                }
                case MessageBlock.Attachment a -> {
                    m.put("name", a.name());
                    m.put("attachmentId", a.attachmentId());
                    m.put("kind", a.kind());
                }
            }
            out.add(m);
        }
        return out;
    }

    private static String chatMarkdown(String sessionId, String userId, String account,
                                       List<ChatMessage> messages) {
        var sb = new StringBuilder();
        sb.append("# 对话记录 ").append(sessionId).append("\n\n");
        sb.append("- 用户：").append(userId).append("\n- 账户：").append(account)
            .append("\n- 导出时间：").append(Instant.now()).append("\n- 消息数：")
            .append(messages.size()).append("\n\n");
        for (ChatMessage m : messages) {
            sb.append("## ").append(m.role() == ChatMessage.Role.USER ? "用户" : "助手")
                .append(" · ").append(m.timestamp()).append("\n\n");
            if (m.content() != null && !m.content().isBlank()) {
                sb.append(m.content().strip()).append("\n\n");
            }
            if (m.hasBlocks()) {
                for (MessageBlock b : m.blocks()) {
                    switch (b) {
                        case MessageBlock.ToolUse u -> sb.append("> ⇢ 调用 `").append(u.name())
                            .append("` ").append(u.argsSummary()).append("\n");
                        case MessageBlock.ToolResult r -> sb.append("> ⇠ ").append(r.name())
                            .append(" → ").append(r.summary()).append("\n");
                        case MessageBlock.Attachment a -> sb.append("> 📎 ").append(a.name()).append("\n");
                        default -> { }
                    }
                }
                if (m.blocks().stream().anyMatch(b -> b instanceof MessageBlock.ToolUse
                        || b instanceof MessageBlock.ToolResult || b instanceof MessageBlock.Attachment)) {
                    sb.append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static String csv(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) return "\uFEFF";
        var keys = new LinkedHashSet<String>();
        for (var m : rows) keys.addAll(m.keySet());
        var sb = new StringBuilder("\uFEFF");
        sb.append(String.join(",", keys)).append('\n');
        for (var m : rows) {
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                sb.append(csvCell(value(m.get(k))));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String value(Object v) {
        if (v == null) return "";
        if (v instanceof String || v instanceof Number || v instanceof Boolean) return String.valueOf(v);
        return JsonUtils.toJson(v);
    }

    /** RFC4180 转义 + 防 CSV 公式注入（= + - @ 开头加单引号）。 */
    private static String csvCell(String raw) {
        String s = raw == null ? "" : raw;
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        boolean quote = s.indexOf(',') >= 0 || s.indexOf('"') >= 0
            || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0;
        if (!quote) return s;
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static Path latestBacktest() {
        Path dir = DataLayout.outputsDir().resolve("backtest");
        if (!Files.isDirectory(dir)) return null;
        try (var stream = Files.list(dir)) {
            return stream.filter(p -> p.getFileName().toString().endsWith(".json")
                    && !p.getFileName().toString().equals("log.jsonl"))
                .max(Comparator.comparingLong(p -> {
                    try { return Files.getLastModifiedTime(p).toMillis(); }
                    catch (Exception e) { return 0L; }
                })).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private static void download(HttpExchange ctx, String filename, String contentType,
                                 String text) throws Exception {
        ctx.setHeader("Content-Type", contentType);
        ctx.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        ctx.sendText(200, text);
    }

    private static int parseInt(String raw, int fallback, int min, int max) {
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(raw.strip())));
        } catch (Exception e) {
            return fallback;
        }
    }
}
