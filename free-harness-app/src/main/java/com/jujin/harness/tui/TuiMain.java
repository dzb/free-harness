package com.jujin.harness.tui;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import com.jujin.harness.chat.ChatAgent;
import com.jujin.harness.market.DataLayout;

/**
 * free-harness TUI — JLine 3 终端客户端（agent 全流程交互面）。
 *
 * <p>布局：彩色状态栏 + 命令补全 + 历史记录 + 行编辑。
 * 纯 HTTP 客户端零业务逻辑——后端是唯一真源。
 * 端口发现/历史文件走 {@link DataLayout}（尊重 HARNESS_DATA_DIR，2026-11-07 前
 * 硬编码 ~/.free-harness 与后端写入路径不同源）。
 */
public final class TuiMain {

    // ── 颜色体系 ──
    private static final String R = "\u001b[0m";
    private static final String DIM = "\u001b[2m";
    private static final String BOLD = "\u001b[1m";
    private static final String GREEN = "\u001b[38;5;114m";
    private static final String CYAN = "\u001b[38;5;81m";
    private static final String YELLOW = "\u001b[38;5;179m";
    private static final String RED = "\u001b[38;5;174m";
    private static final String BLUE = "\u001b[38;5;75m";

    private static final String[] COMMANDS = {
        "/diag", "/inv", "/bt", "/search", "/alerts", "/tools",
        "/new", "/sessions", "/switch", "/attach", "/help", "/quit"
    };

    /** LLM 错误条件 → 终端文案（与前端 ERROR_CONDITION_TEXT 同口径）。 */
    private static final Map<String, String> ERROR_CONDITION_TEXT = Map.of(
        "unauthorized", "鉴权失败（API Key 无效或过期）",
        "insufficient-balance", "余额不足，请充值后重试",
        "too-large", "请求体积超限",
        "rate-limited", "触发限流，请稍后重试",
        "server-busy", "服务繁忙，请稍后重试",
        "network", "网络异常，请检查连接",
        "other", "请求失败");

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl;
    private String pendingCallId;
    private String pendingToolName;
    private int toolCount;
    /** 多会话：当前活动会话（/api/chat/session 生命周期；空 = 未建，首条消息服务端自建）。 */
    private String activeSessionId = "";
    /** 待发附件（/attach 上传后的 id+名），随下一条消息发出后清空。 */
    private final List<Map<String, String>> pendingAttachments = new java.util.ArrayList<>();

    public TuiMain(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    public static void main(String[] args) throws Exception {
        String url = null;
        for (int i = 0; i < args.length; i++)
            if ("--url".equals(args[i]) && i + 1 < args.length) url = args[++i];
        if (url == null) url = discoverBaseUrl();

        var tui = new TuiMain(url);
        Terminal terminal = TerminalBuilder.builder().system(true).build();
        var reader = LineReaderBuilder.builder()
            .terminal(terminal)
            .completer(tui.completer())
            .variable(LineReader.HISTORY_FILE,
                DataLayout.dataRoot().resolve("tui_history"))
            .build();

        banner(terminal);
        if (!tui.healthCheck()) {
            println(terminal, RED + "  ✗ 后端不可达: " + url + R);
            println(terminal, DIM + "  → 先启动: java -jar free-harness-app/target/free-harness.jar" + R);
            return;
        }
        tui.loadStatus(terminal);
        tui.restoreSession(terminal);

        while (true) {
            try {
                String line = reader.readLine(
                    new AttributedStringBuilder()
                        .append(GREEN + "local" + R + DIM + " ❯ " + R).toAnsi());
                if (line == null || line.strip().isEmpty()) continue;
                line = line.strip();
                if (line.startsWith("/")) {
                    if (line.equals("/quit") || line.equals("/q") || line.equals("/exit")) break;
                    tui.command(line, terminal);
                } else if (tui.pendingCallId != null
                        && (line.equalsIgnoreCase("y") || line.equalsIgnoreCase("n"))) {
                    tui.respondPending(line.equalsIgnoreCase("y"), terminal);
                } else {
                    tui.chat(line, terminal);
                }
            } catch (UserInterruptException ignored) {
            } catch (EndOfFileException e) { break;
            } catch (Exception e) {
                err(terminal, e.getMessage());
            }
        }
        println(terminal, DIM + "  再见" + R);
    }

    static String discoverBaseUrl() {
        try {
            Path f = DataLayout.runtimeDir().resolve("http.port");
            if (Files.exists(f)) return "http://127.0.0.1:" + Files.readString(f).strip();
        } catch (Exception ignored) { }
        return "http://127.0.0.1:8080";
    }

    private boolean healthCheck() {
        try {
            return http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/healthz"))
                .timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        } catch (Exception e) { return false; }
    }

    private void loadStatus(Terminal terminal) {
        try {
            var tools = Json.parse(getRaw("/api/tools"));
            @SuppressWarnings("unchecked")
            var abilities = (List<Map<String, Object>>) tools.get("abilities");
            toolCount = 0;
            if (abilities != null)
                for (var a : abilities)
                    if (a.get("tools") instanceof List<?> tl) toolCount += tl.size();
            var b = new AttributedStringBuilder();
            b.append("  ✓ ", AttributedStyle.DEFAULT.foreground(114));
            b.append("connected · " + abilities.size() + " abilities · " + toolCount + " tools",
                AttributedStyle.DEFAULT.foreground(245));
            b.append("  |  /help", AttributedStyle.DEFAULT.foreground(238));
            terminal.writer().println(b.toAnsi());
        } catch (Exception ignored) { toolCount = 0; }
    }

    // ── Tab 补全 ──

    private Completer completer() {
        return (rdr, line, candidates) -> {
            String word = line.word().strip();
            if (word.startsWith("/"))
                for (String cmd : COMMANDS)
                    if (cmd.startsWith(word)) candidates.add(new Candidate(cmd));
        };
    }

    // ── 命令分发 ──

    private void command(String line, Terminal terminal) throws Exception {
        String[] parts = line.split("\\s+", 4);
        switch (parts[0]) {
            case "/help", "/h" -> help(terminal);
            case "/tools" -> section(terminal, "工具面", getRaw("/api/tools"));
            case "/alerts" -> section(terminal, "预警", getRaw("/api/alerts"));
            case "/search" -> {
                if (parts.length < 2) { hint(terminal, "/search <关键词>"); break; }
                var hits = Json.parse(getRaw("/api/diagnosis/search?q="
                    + java.net.URLEncoder.encode(parts[1], StandardCharsets.UTF_8) + "&limit=8"));
                @SuppressWarnings("unchecked")
                var results = (List<Map<String, Object>>) hits.get("results");
                if (results == null || results.isEmpty()) { dim(terminal, "  无匹配诊断记录"); break; }
                header(terminal, "诊断历史: " + parts[1]);
                for (var r : results) {
                    var b = new AttributedStringBuilder();
                    b.append("  ").append(str(r, "date"), AttributedStyle.DEFAULT.foreground(245));
                    b.append("  ").append(str(r, "code"), AttributedStyle.DEFAULT.foreground(75));
                    b.append(" ").append(str(r, "name"), AttributedStyle.DEFAULT.foreground(250));
                    b.append("  [").append(str(r, "decision"), AttributedStyle.DEFAULT.foreground(179)).append("]");
                    terminal.writer().println(b.toAnsi());
                }
            }
            case "/inv" -> {
                String path = parts.length >= 2 ? "/api/invalidations?code=" + parts[1] : "/api/invalidations";
                var data = Json.parse(getRaw(path));
                @SuppressWarnings("unchecked")
                var tickets = (List<Map<String, Object>>) data.get("tickets");
                if (tickets == null || tickets.isEmpty()) { dim(terminal, "  暂无验证单"); break; }
                header(terminal, "判断验证账本 (" + data.get("count") + " 条)");
                for (var t : tickets) {
                    var b = new AttributedStringBuilder();
                    b.append("  #").append(str(t, "id"), AttributedStyle.DEFAULT.foreground(75));
                    b.append(" ").append(str(t, "code")).append(" ").append(str(t, "name"));
                    b.append(" [").append(str(t, "decision")).append("]");
                    b.append("  ").append(str(t, "verdict"),
                        "pending".equals(str(t, "verdict"))
                            ? AttributedStyle.DEFAULT.foreground(179)
                            : AttributedStyle.DEFAULT.foreground(245));
                    terminal.writer().println(b.toAnsi());
                    dim(terminal, "    " + str(t, "invalidation"));
                }
            }
            case "/bt" -> {
                if (parts.length < 4) { hint(terminal, "/bt <策略> <起YYYY-MM-DD> <止YYYY-MM-DD>"); break; }
                backtest(parts[1], parts[2], parts[3], terminal);
            }
            case "/new" -> {
                var resp = postJson("/api/chat/session/new?userId=" + ChatAgent.DEFAULT_USER_ID, Map.of());
                activeSessionId = str(resp, "sessionId");
                println(terminal, GREEN + "  ✓ 新会话 " + activeSessionId + R);
            }
            case "/sessions" -> listSessions(terminal);
            case "/switch" -> {
                if (parts.length < 2) { hint(terminal, "/switch <序号|会话id前缀> — 先 /sessions 查看"); break; }
                switchSession(parts[1], terminal);
            }
            case "/attach" -> {
                if (parts.length < 2) { hint(terminal, "/attach <文件路径>（报告/截图 ≤4.5MB）"); break; }
                attachFile(parts[1], terminal);
            }
            case "/diag" -> {
                if (parts.length < 2) { hint(terminal, "/diag <code> [风格] [模式] [账户]"); break; }
                String style = parts.length > 2 ? parts[2] : "value";
                String mode = parts.length > 3 ? parts[3] : "light";
                // 账户上下文（第 4 参缺省 local——与 web/chat 同源；长期记忆按账户召回）
                String account = parts.length > 4 ? parts[4] : ChatAgent.DEFAULT_USER_ID;
                dim(terminal, "  诊股 " + parts[1] + " (" + style + "/" + mode + " · 账户 " + account + ") …");
                streamSSE("/api/analysis/" + parts[1] + "/stream?investStyle=" + style
                    + "&mode=" + mode + "&account=" + java.net.URLEncoder.encode(account, StandardCharsets.UTF_8),
                    terminal);
            }
            default -> hint(terminal, "未知命令 " + parts[0] + " — /help 查看");
        }
    }

    // ── chat（含 HITL）──

    private void chat(String message, Terminal terminal) throws Exception {
        // userId 与 web chat 同源（ChatAgent.DEFAULT_USER_ID）——用户画像不因客户端分叉。
        // 流式端点：delta 逐字渲染 + tool 轨迹实时 + result 复用 POST 同形状。
        var ids = new StringBuilder();
        for (var a : pendingAttachments) {
            if (ids.length() > 0) ids.append(',');
            ids.append(a.get("id"));
        }
        var url = new StringBuilder(baseUrl).append("/api/chat/stream?userId=")
            .append(ChatAgent.DEFAULT_USER_ID)
            .append("&message=").append(java.net.URLEncoder.encode(message, StandardCharsets.UTF_8));
        if (!activeSessionId.isEmpty())
            url.append("&sessionId=").append(java.net.URLEncoder.encode(activeSessionId));
        if (ids.length() > 0)
            url.append("&attachmentIds=").append(java.net.URLEncoder.encode(ids.toString()));
        pendingAttachments.clear();
        streamChat(url.toString(), terminal);
    }

    /** 对话 SSE 流读取（delta/tool/usage/result/error——与诊断流同一读取模式）。 */
    private void streamChat(String url, Terminal terminal) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMinutes(30)).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            println(terminal, RED + "  HTTP " + resp.statusCode() + R);
            return;
        }
        boolean deltaPrinted = false;
        try (var rdr = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = rdr.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String payload = line.substring(5).strip();
                if (payload.isEmpty()) continue;
                var ev = Json.parse(payload);
                switch (str(ev, "status")) {
                    case "delta" -> {
                        if (!deltaPrinted) { print(terminal, "  "); deltaPrinted = true; }
                        print(terminal, str(ev, "text"));
                    }
                    case "tool" -> {
                        if (deltaPrinted) { println(terminal, R); deltaPrinted = false; }
                        var b = new AttributedStringBuilder();
                        b.append("  🔧 ").append(str(ev, "tool"), AttributedStyle.DEFAULT.foreground(81));
                        String args = str(ev, "argsSummary");
                        if (!args.isBlank()) b.append(DIM + " " + args + R);
                        b.append(DIM + "  " + str(ev, "elapsedMs") + "ms" + R);
                        terminal.writer().println(b.toAnsi());
                    }
                    case "usage" -> {
                        long prompt = Long.parseLong(str(ev, "prompt").isEmpty() ? "-1" : str(ev, "prompt"));
                        long hit = Long.parseLong(str(ev, "cacheHit").isEmpty() ? "-1" : str(ev, "cacheHit"));
                        long comp = Long.parseLong(str(ev, "completion").isEmpty() ? "-1" : str(ev, "completion"));
                        var b = new AttributedStringBuilder();
                        b.append("  ⚡ ", AttributedStyle.DEFAULT.foreground(238));
                        if (hit >= 0 && prompt > 0)
                            b.append("cache " + Math.round(hit * 100f / prompt) + "%  ",
                                AttributedStyle.DEFAULT.foreground(114));
                        b.append(fmtTokens(prompt + comp) + " tok", AttributedStyle.DEFAULT.foreground(238));
                        terminal.writer().println(b.toAnsi());
                    }
                    case "result" -> {
                        boolean streamed = deltaPrinted;
                        if (streamed) { println(terminal, R); deltaPrinted = false; }
                        @SuppressWarnings("unchecked")
                        var data = (Map<String, Object>) ev.get("data");
                        if (data != null) renderChat(data, terminal, streamed);
                    }
                    case "error" -> {
                        if (deltaPrinted) { println(terminal, R); deltaPrinted = false; }
                        String hint = ERROR_CONDITION_TEXT.getOrDefault(str(ev, "condition"), "请求失败");
                        println(terminal, RED + "  ❌ " + hint
                            + (str(ev, "message").isEmpty() ? "" : "\n  " + str(ev, "message")) + R);
                    }
                    default -> { }
                }
            }
        }
        if (deltaPrinted) println(terminal, R);
    }

    private static String fmtTokens(long n) {
        return n >= 1000 ? (n / 1000.0) >= 10 ? String.valueOf(n / 1000) + "k"
            : String.format("%.1fk", n / 1000.0) : String.valueOf(n);
    }

    // ── 多会话与附件 ──

    private void listSessions(Terminal terminal) throws Exception {
        var data = Json.parse(getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID));
        @SuppressWarnings("unchecked")
        var sessions = (List<Map<String, Object>>) data.get("sessions");
        if (sessions == null || sessions.isEmpty()) { dim(terminal, "  （无会话——直接输入文字开始）"); return; }
        header(terminal, "会话 (" + sessions.size() + ")");
        int i = 1;
        for (var ssn : sessions) {
            String sid = str(ssn, "sessionId");
            boolean current = sid.equals(str(data, "current"));
            var b = new AttributedStringBuilder();
            b.append("  ").append(String.valueOf(i), AttributedStyle.DEFAULT.foreground(238));
            b.append(current ? " ● " : "   ", AttributedStyle.DEFAULT.foreground(114));
            b.append(str(ssn, "preview").isEmpty() ? "（新会话）" : str(ssn, "preview"),
                AttributedStyle.DEFAULT.foreground(250));
            b.append(DIM + "  " + str(ssn, "messageCount") + "条 · " + sid.substring(0, Math.min(13, sid.length())) + R);
            terminal.writer().println(b.toAnsi());
            i++;
        }
        dim(terminal, "  /switch <序号> 切换 · /new 新建");
    }

    private void switchSession(String ref, Terminal terminal) throws Exception {
        var data = Json.parse(getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID));
        @SuppressWarnings("unchecked")
        var sessions = (List<Map<String, Object>>) data.get("sessions");
        String target = null;
        if (sessions != null) {
            if (ref.matches("\\d+")) {
                int idx = Integer.parseInt(ref);
                if (idx >= 1 && idx <= sessions.size()) target = str(sessions.get(idx - 1), "sessionId");
            } else {
                for (var ssn : sessions)
                    if (str(ssn, "sessionId").startsWith(ref)) { target = str(ssn, "sessionId"); break; }
            }
        }
        if (target == null) { err(terminal, "会话不存在: " + ref); return; }
        var resp = postJson("/api/chat/session/switch?userId=" + ChatAgent.DEFAULT_USER_ID
            + "&sessionId=" + java.net.URLEncoder.encode(target), Map.of());
        activeSessionId = str(resp, "sessionId");
        @SuppressWarnings("unchecked")
        var messages = (List<Map<String, Object>>) resp.get("messages");
        println(terminal, GREEN + "  ✓ 已切换 " + activeSessionId + "（"
            + (messages != null ? messages.size() : 0) + " 条历史）" + R);
    }

    private void attachFile(String path, Terminal terminal) throws Exception {
        var file = java.nio.file.Path.of(path.strip().replaceAll("^[\"]|[\"]$", ""));
        if (!java.nio.file.Files.isRegularFile(file)) { err(terminal, "文件不存在: " + path); return; }
        long size = java.nio.file.Files.size(file);
        if (size > 4_500_000) { err(terminal, "文件过大 " + size + "B（上限 4.5MB）"); return; }
        String name = file.getFileName().toString();
        String mime = guessMime(name);
        String b64 = Base64.getEncoder().encodeToString(java.nio.file.Files.readAllBytes(file));
        var resp = postJson("/api/chat/attachment",
            Map.of("userId", ChatAgent.DEFAULT_USER_ID, "name", name, "mime", mime, "base64", b64));
        pendingAttachments.add(Map.of("id", str(resp, "attachmentId"), "name", str(resp, "name")));
        var b = new AttributedStringBuilder();
        b.append("  📎 ", AttributedStyle.DEFAULT.foreground(179));
        b.append(str(resp, "name"), AttributedStyle.DEFAULT.foreground(250));
        b.append(DIM + "（" + str(resp, "kind") + "，待发 " + pendingAttachments.size() + " 个）" + R);
        terminal.writer().println(b.toAnsi());
    }

    private static String guessMime(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".md")) return "text/markdown";
        return "application/octet-stream";
    }

    /** 启动时恢复当前会话 id（不打印历史——REPL 不刷屏）。 */
    private void restoreSession(Terminal terminal) {
        try {
            var data = Json.parse(getRaw("/api/chat/history?userId=" + ChatAgent.DEFAULT_USER_ID));
            String current = str(data, "current");
            if (!current.isEmpty()) {
                activeSessionId = current;
                dim(terminal, "  会话 " + current.substring(0, Math.min(13, current.length()))
                    + " · /sessions 查看 · /new 新建");
            }
        } catch (Exception ignored) { }
    }

    private void renderChat(Map<String, Object> resp, Terminal terminal) throws Exception {
        renderChat(resp, terminal, false);
    }

    /** streamed=true：正文已由 delta 逐字渲染——TEXT/TOOL_TRACE 不重复打印（审批/诊断升级仍处理）。 */
    private void renderChat(Map<String, Object> resp, Terminal terminal, boolean streamed) throws Exception {
        String type = str(resp, "type");
        String text = str(resp, "text");
        switch (type) {
            case "APPROVAL_REQUEST" -> {
                pendingCallId = str(resp, "toolCallId");
                pendingToolName = str(resp, "toolName");
                var b = new AttributedStringBuilder();
                b.append("  ⏸ 需要批准: ", AttributedStyle.DEFAULT.foreground(179));
                b.append(pendingToolName, AttributedStyle.BOLD.foreground(179));
                terminal.writer().println(b.toAnsi());
                String args = str(resp, "toolArgsJson");
                if (!args.isBlank() && !args.equals("{}")) dim(terminal, "    参数: " + args);
                dim(terminal, "    批准输入 y / 拒绝输入 n");
            }
            case "DIAGNOSIS_STREAMING" -> {
                println(terminal, CYAN + "  " + text + R);
                String streamUrl = str(resp, "streamUrl");
                if (!streamUrl.isEmpty()) streamSSE(streamUrl, terminal);
            }
            case "TEXT", "TOOL_TRACE" -> {
                if (streamed) break;   // delta 已逐字渲染过
                println(terminal, GREEN + "  " + text.replace("\n", "\n  ") + R);
            }
        }
    }

    private void respondPending(boolean allow, Terminal terminal) throws Exception {
        String callId = pendingCallId;
        pendingCallId = null;
        Map<String, Object> resp = postJson("/api/chat/hitl/respond",
            Map.of("toolCallId", callId, "decision", allow ? "allow" : "deny"));
        String reply = str(resp, "text");
        var b = new AttributedStringBuilder();
        b.append("  " + (allow ? "✓ 已批准 · " : "✗ 已拒绝 · "),
            AttributedStyle.DEFAULT.foreground(allow ? 114 : 174));
        b.append(reply.replace("\n", "\n  "), AttributedStyle.DEFAULT.foreground(250));
        terminal.writer().println(b.toAnsi());
    }

    // ── 诊股 SSE 流 ──

    private void streamSSE(String pathAndQuery, Terminal terminal) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
            .timeout(Duration.ofMinutes(40)).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            println(terminal, RED + "  HTTP " + resp.statusCode() + R);
            return;
        }
        try (var rdr = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = rdr.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String payload = line.substring(5).strip();
                if (payload.isEmpty()) continue;
                var ev = Json.parse(payload);
                String node = str(ev, "node");
                String status = str(ev, "status");
                if ("result".equals(status)) { renderResult(ev, terminal); continue; }

                boolean ask = node.startsWith("ask_");
                boolean isError = "error".equals(status);
                String progress = str(ev, "progress");
                var b = new AttributedStringBuilder();
                b.append("  ").append(progress.isEmpty() ? "  " : progress, AttributedStyle.DEFAULT.foreground(238));
                b.append("% ").append(str(ev, "label"), AttributedStyle.DEFAULT.foreground(250));
                if (ask) b.append("  (追问)", AttributedStyle.DEFAULT.foreground(179));
                if (isError) b.append("  ✗ " + str(ev, "message"), AttributedStyle.DEFAULT.foreground(174));
                b.append("  " + status, AttributedStyle.DEFAULT.foreground(238));
                terminal.writer().println(b.toAnsi());

                if ("done".equals(status) && ("manager".equals(node) || node.startsWith("ask_"))) {
                    @SuppressWarnings("unchecked")
                    var extra = ev.get("extra") != null ? (Map<String, Object>) ev.get("extra") : Map.<String, Object>of();
                    Object summary = extra.get("summary");
                    if (summary != null && !String.valueOf(summary).isBlank())
                        println(terminal, DIM + "    " + String.valueOf(summary).replace("\n", "\n    ") + R);
                }
            }
        }
    }

    private void renderResult(Map<String, Object> ev, Terminal terminal) {
        @SuppressWarnings("unchecked")
        var extra = ev.get("extra") != null ? (Map<String, Object>) ev.get("extra") : Map.<String, Object>of();
        var b = new AttributedStringBuilder();
        b.append("\n  ══ 诊断完成 ══", AttributedStyle.BOLD.foreground(114));
        terminal.writer().println(b.toAnsi());
        b = new AttributedStringBuilder();
        b.append("  决策=", AttributedStyle.DEFAULT.foreground(245));
        b.append(str(extra, "decision"), AttributedStyle.BOLD.foreground(114));
        b.append("  置信=", AttributedStyle.DEFAULT.foreground(245));
        b.append(str(extra, "confidence") + "%", AttributedStyle.DEFAULT.foreground(250));
        b.append("  仓位=", AttributedStyle.DEFAULT.foreground(245));
        b.append(str(extra, "position") + "%", AttributedStyle.DEFAULT.foreground(250));
        terminal.writer().println(b.toAnsi());
        Object reasoning = extra.get("reasoning");
        if (reasoning != null && !String.valueOf(reasoning).isBlank())
            println(terminal, DIM + "  " + String.valueOf(reasoning).replace("\n", "\n  ") + R);
    }

    // ── 回测 ──

    private void backtest(String strategy, String start, String end, Terminal terminal) throws Exception {
        Map<String, Object> resp = postJson("/api/backtest/jobs",
            Map.of("strategy", strategy, "start", start, "end", end));
        String id = str(resp, "id");
        println(terminal, DIM + "  回测 job: " + id + " — 轮询中…" + R);
        for (int i = 0; i < 120; i++) {
            Thread.sleep(10_000);
            var job = Json.parse(getRaw("/api/backtest/jobs/" + id));
            String status = str(job, "status");
            if ("completed".equals(status)) {
                @SuppressWarnings("unchecked")
                var result = job.get("result") != null ? (Map<String, Object>) job.get("result") : Map.<String, Object>of();
                @SuppressWarnings("unchecked")
                var metrics = result.get("metrics") != null ? (Map<String, Object>) result.get("metrics") : Map.<String, Object>of();
                header(terminal, "回测完成: " + strategy + " " + start + "→" + end);
                metric(terminal, "收益", str(metrics, "totalReturn"));
                metric(terminal, "年化", str(metrics, "annualizedReturn"));
                metric(terminal, "回撤", str(metrics, "maxDrawdown"));
                metric(terminal, "夏普", str(metrics, "sharpe"));
                metric(terminal, "胜率", str(metrics, "winRate"));
                metric(terminal, "交易数", str(metrics, "totalTrades"));
                return;
            }
            if ("failed".equals(status)) {
                println(terminal, RED + "  回测失败: " + str(job, "error") + R);
                return;
            }
            print(terminal, DIM + "." + R);
        }
        println(terminal, YELLOW + "  轮询超时 — job " + id + " 仍在后台" + R);
    }

    // ── 布局 ──

    private static void header(Terminal t, String title) {
        var b = new AttributedStringBuilder();
        b.append("\n  " + title, AttributedStyle.BOLD.foreground(75));
        b.append("  " + "─".repeat(Math.max(4, 50 - title.length())),
            AttributedStyle.DEFAULT.foreground(238));
        t.writer().println(b.toAnsi());
    }

    private static void metric(Terminal t, String label, String value) {
        var b = new AttributedStringBuilder();
        b.append("  " + label + ": ", AttributedStyle.DEFAULT.foreground(245));
        b.append(value, AttributedStyle.DEFAULT.foreground(250));
        t.writer().println(b.toAnsi());
    }

    private static void println(Terminal t, String s) { t.writer().println(s); t.flush(); }
    private static void print(Terminal t, String s) { t.writer().print(s); t.flush(); }
    private static void dim(Terminal t, String s) { t.writer().println(DIM + s + R); }
    private static void hint(Terminal t, String s) { t.writer().println(YELLOW + "  " + s + R); }

    private void section(Terminal t, String title, String rawJson) {
        header(t, title);
        println(t, DIM + "  " + rawJson.replace(",", ",\n  ").replace("{", "")
            .replace("}", "").replace("[", "").replace("]", "").strip() + R);
    }

    private void help(Terminal t) {
        t.writer().println(new AttributedStringBuilder()
            .append("\n  命令", AttributedStyle.BOLD.foreground(75)).toAnsi());
        for (String[] cmd : new String[][]{
                {"/diag <code> [风格] [模式] [账户]", "流式诊股（含追问事件）"},
                {"/inv [code]", "判断验证账本"},
                {"/bt <策略> <起> <止>", "提交回测 job"},
                {"/search <关键词>", "诊断历史全文搜索"},
                {"/alerts", "价格预警"},
                {"/tools", "agent 工具面"},
                {"/new", "新建会话（多会话）"},
                {"/sessions", "会话列表（● = 当前）"},
                {"/switch <序号|id前缀>", "切换会话"},
                {"/attach <路径>", "上传附件（报告/截图，随下一条消息发出）"},
                {"/quit", "退出"}}) {
            var b = new AttributedStringBuilder();
            b.append("  " + cmd[0], AttributedStyle.DEFAULT.foreground(75));
            b.append("  " + cmd[1], AttributedStyle.DEFAULT.foreground(245));
            t.writer().println(b.toAnsi());
        }
        dim(t, "\n  直接输入文字 = 对话（工具循环 + 审批）\n");
    }

    private static void banner(Terminal t) {
        var b = new AttributedStringBuilder();
        b.append("\n  free-harness", AttributedStyle.BOLD.foreground(114));
        b.append("  agent terminal\n", AttributedStyle.DEFAULT.foreground(245));
        b.append("  " + "─".repeat(44), AttributedStyle.DEFAULT.foreground(238));
        t.writer().println(b.toAnsi());
    }

    private static void err(Terminal t, String msg) {
        t.writer().println(new AttributedStringBuilder()
            .append("  ✗ " + msg, AttributedStyle.DEFAULT.foreground(174)).toAnsi());
    }

    // ── HTTP ──

    private String getRaw(String path) throws Exception {
        var resp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(60)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200)
            throw new IllegalStateException("HTTP " + resp.statusCode());
        return resp.body();
    }

    private Map<String, Object> postJson(String path, Object body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofMinutes(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400)
            throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + resp.body());
        return Json.parse(resp.body());
    }

    static final class Json {
        static Map<String, Object> parse(String raw) {
            try {
                var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(raw);
                return obj != null ? obj.toMap() : new java.util.LinkedHashMap<>();
            } catch (Exception e) { return new java.util.LinkedHashMap<>(); }
        }
        static String write(Object o) {
            return com.jujin.freeway.commons.json.JsonUtils.toJson(o);
        }
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m != null ? m.get(k) : null;
        return v != null ? String.valueOf(v) : "";
    }
}
