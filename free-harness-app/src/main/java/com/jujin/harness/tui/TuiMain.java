package com.jujin.harness.tui;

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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * free-harness TUI — agent 时代的终端客户端（路线：先 TUI 跑通整体流程，再重构 Web）。
 *
 * <p>纯 HTTP 客户端，零业务逻辑——后端是唯一的真源。覆盖 agent 全流程：
 * <pre>
 *   直接输入文字         → chat（工具循环；待审批时终端内 y/n 批准，恢复后继续）
 *   /diag 600519 [风格] [模式]  → SSE 流式诊股（含 ask_analyst 追问事件）
 *   /inv [code]          → 判断验证账本；/inv settle &lt;id&gt; &lt;verdict&gt; [note]
 *   /bt strategy start end      → 提交回测 job 并轮询到完成
 *   /search &lt;关键词&gt;     → 诊断历史全文搜索（FTS）
 *   /alerts / /tools / /help / /quit
 * </pre>
 *
 * <p>启动：{@code java -cp free-harness.jar com.jujin.harness.tui.TuiMain [--url URL]}
 * （缺省从 ~/.free-harness/runtime/http.port 发现本地后端）。
 */
public final class TuiMain {

    // ── ANSI ────────────────────────────────────────────────
    private static final String C_RESET = "\u001b[0m";
    private static final String C_DIM = "\u001b[2m";
    private static final String C_GREEN = "\u001b[32m";
    private static final String C_CYAN = "\u001b[36m";
    private static final String C_YELLOW = "\u001b[33m";
    private static final String C_RED = "\u001b[31m";
    private static final String C_BOLD = "\u001b[1m";

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl;
    /** 待批复的审批单（chat 返回 APPROVAL_REQUEST 时记录，y/n 回答用）。 */
    private String pendingCallId;
    private String pendingToolName;

    public TuiMain(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    public static void main(String[] args) throws Exception {
        String url = null;
        for (int i = 0; i < args.length; i++) {
            if ("--url".equals(args[i]) && i + 1 < args.length) url = args[++i];
        }
        if (url == null) url = discoverBaseUrl();
        System.out.println(C_BOLD + "free-harness TUI" + C_RESET + C_DIM + " → " + url + C_RESET);
        var tui = new TuiMain(url);
        if (!tui.healthCheck()) {
            System.out.println(C_RED + "后端不可达 — 先启动 free-harness（或 --url 指定地址）" + C_RESET);
            return;
        }
        tui.repl();
    }

    /** 本地端口发现：~/.free-harness/runtime/http.port。 */
    static String discoverBaseUrl() {
        try {
            Path portFile = Path.of(System.getProperty("user.home"),
                ".free-harness/runtime/http.port");
            if (Files.exists(portFile)) {
                return "http://127.0.0.1:" + Files.readString(portFile).strip();
            }
        } catch (Exception ignored) { }
        return "http://127.0.0.1:8080";
    }

    private boolean healthCheck() {
        try {
            var resp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/healthz"))
                    .timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    // ── REPL ────────────────────────────────────────────────

    private void repl() throws Exception {
        System.out.println(C_DIM + "直接输入=对话 | /diag 代码 [风格] [模式] | /inv [code] | "
            + "/bt 策略 起 止 | /search 词 | /alerts | /tools | /help | /quit" + C_RESET);
        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        while (true) {
            System.out.print(C_GREEN + "free-harness> " + C_RESET);
            System.out.flush();
            String line = reader.readLine();
            if (line == null) return;
            line = line.strip();
            if (line.isEmpty()) continue;

            try {
                if (line.startsWith("/")) {
                    if (!command(line)) return;   // /quit
                } else if (pendingCallId != null
                        && (line.equalsIgnoreCase("y") || line.equalsIgnoreCase("n"))) {
                    respondPending(line.equalsIgnoreCase("y"));
                } else {
                    chat(line);
                }
            } catch (Exception e) {
                System.out.println(C_RED + "错误: " + e.getMessage() + C_RESET);
            }
        }
    }

    private boolean command(String line) throws Exception {
        String[] parts = line.split("\\s+", 4);
        switch (parts[0]) {
            case "/quit", "/exit", "/q" -> { return false; }
            case "/help", "/h" -> printHelp();
            case "/tools" -> get("/api/tools", true);
            case "/alerts" -> get("/api/alerts", true);
            case "/search" -> {
                if (parts.length < 2) { usage("/search <关键词>"); break; }
                get("/api/diagnosis/search?q=" + java.net.URLEncoder.encode(parts[1], StandardCharsets.UTF_8)
                    + "&limit=8", true);
            }
            case "/inv" -> {
                if (parts.length >= 3 && "settle".equals(parts[1])) {
                    String note = parts.length > 4 ? parts[4] : "";
                    var body = Map.of("id", Long.parseLong(parts[2]), "verdict", parts[3], "note", note);
                    // settle 走 chat 工具面语义等价的直连路由暂缺——经账本查询 + 预留
                    System.out.println(C_YELLOW + "结案请用对话：\"" + parts[2] + " 号验证单 "
                        + parts[3] + "，依据：" + note + "\"（agent 会调 settle_invalidation）" + C_RESET);
                } else if (parts.length >= 2) {
                    get("/api/invalidations?code=" + parts[1], true);
                } else {
                    get("/api/invalidations", true);
                }
            }
            case "/diag" -> {
                if (parts.length < 2) { usage("/diag <code> [风格value|momentum|garp|aigu] [模式light|full]"); break; }
                String style = parts.length > 2 ? parts[2] : "value";
                String mode = parts.length > 3 ? parts[3] : "light";
                streamDiagnosis(parts[1], style, mode);
            }
            case "/bt" -> {
                if (parts.length < 4) { usage("/bt <策略value|momentum|garp|aigu> <起YYYY-MM-DD> <止YYYY-MM-DD>"); break; }
                backtest(parts[1], parts[2], parts[3]);
            }
            default -> usage("未知命令 " + parts[0] + "（/help 查看全部）");
        }
        return true;
    }

    private void printHelp() {
        System.out.println(C_DIM + """
            直接输入文字 = 与 agent 对话（工具循环自动执行；待审批时输入 y/n）
              /diag <code> [风格] [模式]   流式诊股（观察 ask_* 追问事件）
              /inv [code]                 判断验证账本（失效条件待复核清单）
              /bt <策略> <起> <止>         提交回测 job 并等待完成
              /search <关键词>            诊断历史全文搜索
              /alerts                     价格预警列表
              /tools                      agent 当前可见的工具面
              /quit                       退出""" + C_RESET);
    }

    private void usage(String msg) {
        System.out.println(C_YELLOW + msg + C_RESET);
    }

    // ── chat（含 HITL 批准流）───────────────────────────────

    private void chat(String message) throws Exception {
        var body = Map.of("userId", "tui", "message", message);
        Map<String, Object> resp = postJson("/api/chat", body);
        renderChat(resp);
    }

    /** 渲染 chat 响应；APPROVAL_REQUEST 记为待批复。 */
    private void renderChat(Map<String, Object> resp) throws Exception {
        String type = String.valueOf(resp.get("type"));
        String text = String.valueOf(resp.get("text"));
        switch (type) {
            case "APPROVAL_REQUEST" -> {
                pendingCallId = String.valueOf(resp.get("toolCallId"));
                pendingToolName = String.valueOf(resp.get("toolName"));
                System.out.println(C_YELLOW + text + C_RESET);
                System.out.println(C_DIM + "批准输入 y，拒绝输入 n" + C_RESET);
            }
            case "DIAGNOSIS_STREAMING" -> {
                System.out.println(C_CYAN + text + C_RESET);
                Object streamUrl = resp.get("streamUrl");
                if (streamUrl != null) streamSSE(String.valueOf(streamUrl));
            }
            default -> System.out.println(C_CYAN + text + C_RESET);
        }
    }

    private void respondPending(boolean allow) throws Exception {
        var body = Map.of("toolCallId", pendingCallId,
            "decision", allow ? "allow" : "deny");
        pendingCallId = null;
        Map<String, Object> resp = postJson("/api/chat/hitl/respond", body);
        System.out.println(C_DIM + (allow ? "[已批准] " : "[已拒绝] ") + C_RESET
            + (allow ? C_CYAN : C_YELLOW) + String.valueOf(resp.get("text")) + C_RESET);
    }

    // ── 诊股 SSE 流 ─────────────────────────────────────────

    private void streamDiagnosis(String code, String style, String mode) throws Exception {
        System.out.println(C_DIM + "— 诊股 " + code + "（" + style + "/" + mode
            + "）流式输出，Ctrl-C 退出 —" + C_RESET);
        streamSSE("/api/analysis/" + code + "/stream?investStyle=" + style + "&mode=" + mode);
    }

    /** 读取 SSE 流直到 result/EOF。 */
    private void streamSSE(String pathAndQuery) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
            .timeout(Duration.ofMinutes(40)).GET().build();
        HttpResponse<java.io.InputStream> resp =
            http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            System.out.println(C_RED + "HTTP " + resp.statusCode() + ": "
                + new String(resp.body().readAllBytes(), StandardCharsets.UTF_8) + C_RESET);
            return;
        }
        try (var reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(":")) continue;                 // 心跳
                if (!line.startsWith("data:")) continue;
                String payload = line.substring(5).strip();
                if (payload.isEmpty()) continue;
                var ev = Json.parse(payload);
                String node = str(ev, "node");
                String status = str(ev, "status");
                String label = str(ev, "label");
                String progress = str(ev, "progress");
                if ("result".equals(status)) {
                    System.out.println(C_BOLD + C_GREEN + "══ 诊断完成 ══" + C_RESET);
                    System.out.println(str(ev, "extra") == null ? "" : prettyDecision(ev));
                    continue;
                }
                boolean ask = node != null && node.startsWith("ask_");
                String color = "error".equals(status) ? C_RED
                    : ask ? C_YELLOW : C_DIM;
                System.out.println(color + "[" + pad(progress, 3) + "%] " + label
                    + " → " + status
                    + (ask ? "（agent 追问）" : "")
                    + C_RESET);
                if ("done".equals(status) && ask) {
                    // 追问回答的摘要已由服务端放在 extra.summary——整行事件已含，简单展示
                }
                if ("done".equals(status) && ("pm".equals(node) || "manager".equals(node))) {
                    var extra = ev.get("extra") != null ? (Map<?, ?>) ev.get("extra") : Map.of();
                    Object summary = extra.get("summary");
                    if (summary != null)
                        System.out.println(C_CYAN + "  " + String.valueOf(summary).replace("\n", "\n  ") + C_RESET);
                }
            }
        }
    }

    private static String prettyDecision(Map<String, Object> ev) {
        var extra = ev.get("extra") != null ? (Map<?, ?>) ev.get("extra") : Map.of();
        return "决策=" + extra.get("decision") + "  置信=" + extra.get("confidence")
            + "%  仓位=" + extra.get("position") + "%\n依据: " + extra.get("reasoning");
    }

    // ── 回测 job ────────────────────────────────────────────

    private void backtest(String strategy, String start, String end) throws Exception {
        var body = Map.of("strategy", strategy, "start", start, "end", end);
        Map<String, Object> resp = postJson("/api/backtest/jobs", body);
        String id = String.valueOf(resp.get("id"));
        System.out.println(C_DIM + "job 已提交: " + id + " — 轮询中…" + C_RESET);
        for (int i = 0; i < 120; i++) {
            Thread.sleep(10_000);
            Map<String, Object> job = getMap("/api/backtest/jobs/" + id);
            String status = String.valueOf(job.get("status"));
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                if ("completed".equals(status)) {
                    var result = job.get("result") != null ? (Map<?, ?>) job.get("result") : Map.of();
                    var metrics = result.get("metrics") != null ? (Map<?, ?>) result.get("metrics") : Map.of();
                    System.out.println(C_GREEN + "回测完成 " + strategy + " " + start + "→" + end + C_RESET);
                    System.out.println("  收益=" + metrics.get("totalReturn")
                        + "  年化=" + metrics.get("annualizedReturn")
                        + "  回撤=" + metrics.get("maxDrawdown")
                        + "  夏普=" + metrics.get("sharpe")
                        + "  胜率=" + metrics.get("winRate")
                        + "  交易数=" + metrics.get("totalTrades"));
                } else {
                    System.out.println(C_RED + "回测 " + status + ": " + job.get("error") + C_RESET);
                }
                return;
            }
            System.out.print(C_DIM + "." + C_RESET);
            System.out.flush();
        }
        System.out.println(C_YELLOW + "\n轮询超时（20 分钟）— job " + id + " 仍在后台" + C_RESET);
    }

    // ── HTTP helpers ────────────────────────────────────────

    private void get(String path, boolean pretty) throws Exception {
        String raw = getRaw(path);
        System.out.println(prettyRaw(raw));
    }

    private String getRaw(String path) throws Exception {
        var resp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(60)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + resp.body());
        return resp.body();
    }

    private Map<String, Object> getMap(String path) throws Exception {
        return Json.parse(getRaw(path));
    }

    private Map<String, Object> postJson(String path, Object body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofMinutes(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + resp.body());
        return Json.parse(resp.body());
    }

    // ── JSON（uber-jar 内带 freeway-commons，直接复用）──────

    static final class Json {
        static Map<String, Object> parse(String raw) {
            try {
                // 用 jdk 自带不可行 → 借后端同款 freeway JSON？TUI 是独立客户端，
                // 这里手写一个"够用"的解析器代价大——改用 Nashorn 不可用。
                // 实际：uber-jar 里带 freeway-commons，直接反射引用即可。
                return com.jujin.freeway.commons.json.JsonUtils.parseObject(raw).toMap();
            } catch (Exception e) {
                return new LinkedHashMap<>();
            }
        }

        static String write(Object o) {
            return com.jujin.freeway.commons.json.JsonUtils.stringify(o);
        }
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v != null ? String.valueOf(v) : "";
    }

    private static String pad(String s, int n) {
        return " ".repeat(Math.max(0, n - s.length())) + s;
    }

    private static String prettyRaw(String raw) {
        // 粗美化：逗号/大括号换行
        return raw.replace(",", ",\n  ").replace("{", "{\n  ").replace("}", "\n}").replace("[", "[\n  ").replace("]", "\n]");
    }
}
