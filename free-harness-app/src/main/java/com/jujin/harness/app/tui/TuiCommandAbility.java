package com.jujin.harness.app.tui;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.kernel.DataLayout;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * TUI 只读视图的对话入口。
 *
 * <p>TUI 的斜杠命令是客户端交互；这里把“可脱离终端完成的只读视图”暴露成
 * agent 工具，避免对话里为了看账号/预警/运行指标必须切回 TUI。
 *
 * <p>不在这里放：/diag、/bt、/backfill 等动作（已有专用工具）；
 * /key、/setup、/attach、/trace、/quit 等依赖本地终端或密钥输入的命令（不应由对话代执行）。
 */
public final class TuiCommandAbility implements Ability {

    private static final int MAX_OUTPUT = 20_000;
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).build();

    @Override public String id() { return "tui-commands"; }

    @Override public String title() { return "TUI 只读视图"; }

    @Override public String whenToUse() {
        return "用户要求查看 TUI 的账号/持仓/预警/状态/指标/角色/工具目录/覆盖等只读视图时";
    }

    @Override public List<ToolDef> tools(Bindings run) {
        String account = run != null && run.get("account", String.class) != null
            ? run.get("account", String.class) : "default";
        return List.of(ToolDef.builder("tui_command")
            .description("执行 TUI 的只读查看命令（等价于终端里输入 /accounts、/pf、/alerts、"
                + "/search、/inv、/health、/metrics、/roles、/tools、/status、/coverage、/memory）。"
                + "动作类命令请用现有专用工具；/new、/switch、/attach、/trace、/setup、/key、/quit "
                + "是客户端/密钥交互，不能由对话代执行。")
            .param("command", "命令名（不带 /），如 accounts、pf、alerts、search、inv、health、"
                + "metrics、roles、tools、status、coverage、memory")
            .param("arg", "可选参数：search 关键词、inv/coverage/memory 的 6 位代码", false)
            .readOnly().timeoutMs(30_000)
            .executor(args -> execute(
                args.getString("command"),
                args.getString("arg"),
                account))
            .build());
    }

    private String execute(String command, String arg, String account) {
        if (command == null || command.isBlank()) return "缺少 command";
        String cmd = command.strip().toLowerCase();
        if (cmd.startsWith("/")) cmd = cmd.substring(1);
        String encoded = arg == null ? "" : URLEncoder.encode(arg.strip(), StandardCharsets.UTF_8);
        try {
            String path;
            switch (cmd) {
                case "accounts" -> path = "/api/accounts";
                case "pf", "portfolio" -> path = "/api/portfolio?account="
                    + URLEncoder.encode(account, StandardCharsets.UTF_8);
                case "alerts" -> path = "/api/alerts?account="
                    + URLEncoder.encode(account, StandardCharsets.UTF_8);
                case "search" -> {
                    if (encoded.isEmpty()) return "search 需要 arg（关键词）";
                    path = "/api/diagnosis/search?q=" + encoded + "&limit=8";
                }
                case "inv" -> path = encoded.isEmpty()
                    ? "/api/invalidations" : "/api/invalidations?code=" + encoded;
                case "health" -> path = "/api/data/readiness";
                case "metrics" -> path = "/api/metrics";
                case "roles" -> path = "/api/roles";
                case "tools" -> path = "/api/tools";
                case "status" -> path = "/api/setup";
                case "coverage" -> path = encoded.isEmpty()
                    ? "/api/data/coverage" : "/api/data/coverage?code=" + encoded;
                case "memory" -> path = encoded.isEmpty()
                    ? "/api/memory/stats" : "/api/memory?code=" + encoded;
                default -> {
                    return "不支持的只读视图: " + cmd
                        + "。支持 accounts/pf/alerts/search/inv/health/metrics/roles/tools/status/coverage/memory；"
                        + "动作类请用 run_diagnosis/submit_backtest/backfill_data 等专用工具。";
                }
            }
            return get(path);
        } catch (Exception e) {
            return "TUI 视图读取失败: " + e.getMessage();
        }
    }

    private String get(String path) throws Exception {
        Path portFile = DataLayout.ephemeralDir().resolve("http.port");
        if (!Files.isRegularFile(portFile)) return "本地服务端口未知（http.port 不存在）";
        String port = Files.readString(portFile).strip();
        URI uri = URI.create("http://127.0.0.1:" + port + path);
        var req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20)).GET().build();
        var resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() >= 400) {
            return "HTTP " + resp.statusCode() + " " + truncate(resp.body());
        }
        return truncate(resp.body());
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() <= MAX_OUTPUT ? s : s.substring(0, MAX_OUTPUT) + "\n…（已截断）";
    }
}
