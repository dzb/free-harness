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
        "/diag", "/inv", "/bt", "/search", "/alerts", "/tools", "/help", "/quit"
    };

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl;
    private String pendingCallId;
    private String pendingToolName;
    private int toolCount;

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
            case "/diag" -> {
                if (parts.length < 2) { hint(terminal, "/diag <code> [风格] [模式]"); break; }
                String style = parts.length > 2 ? parts[2] : "value";
                String mode = parts.length > 3 ? parts[3] : "light";
                dim(terminal, "  诊股 " + parts[1] + " (" + style + "/" + mode + ") …");
                streamSSE("/api/analysis/" + parts[1] + "/stream?investStyle=" + style + "&mode=" + mode, terminal);
            }
            default -> hint(terminal, "未知命令 " + parts[0] + " — /help 查看");
        }
    }

    // ── chat（含 HITL）──

    private void chat(String message, Terminal terminal) throws Exception {
        // userId 与 web chat 同源（ChatAgent.DEFAULT_USER_ID）——用户画像不因客户端分叉
        Map<String, Object> resp = postJson("/api/chat",
            Map.of("userId", ChatAgent.DEFAULT_USER_ID, "message", message));
        renderChat(resp, terminal);
    }

    private void renderChat(Map<String, Object> resp, Terminal terminal) throws Exception {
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
            default -> println(terminal, GREEN + "  " + text.replace("\n", "\n  ") + R);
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
                {"/diag <code> [风格] [模式]", "流式诊股（含追问事件）"},
                {"/inv [code]", "判断验证账本"},
                {"/bt <策略> <起> <止>", "提交回测 job"},
                {"/search <关键词>", "诊断历史全文搜索"},
                {"/alerts", "价格预警"},
                {"/tools", "agent 工具面"},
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
            return com.jujin.freeway.commons.json.JsonUtils.stringify(o);
        }
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m != null ? m.get(k) : null;
        return v != null ? String.valueOf(v) : "";
    }
}
