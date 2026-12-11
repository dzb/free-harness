package com.jujin.harness.app.tui;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jline.reader.LineReader;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

import com.jujin.harness.app.chat.ChatAgent;

/** 命令组：RESEARCH（B5d 分区路由）。 */
final class TuiResearchCommands implements TuiCommandGroup {

    private final TuiApiClient api;
    private final TuiSessionState state;
    private final TuiChatView chatView;
    private final TuiApprovalView approvals;

    TuiResearchCommands(TuiApiClient api, TuiSessionState state, TuiChatView chatView,
            TuiApprovalView approvals) {
        this.api = api;
        this.state = state;
        this.chatView = chatView;
        this.approvals = approvals;
    }

    @Override public Set<String> commands() {
        return Set.of("/alerts", "/bt", "/diag", "/inv", "/memory", "/pf", "/search", "/val");
    }

    @Override public void handle(String[] parts, Terminal terminal) throws Exception {
        switch (parts[0]) {
            case "/alerts" -> TuiTerminal.section(terminal, "预警", api.getRaw("/api/alerts"));
            case "/search" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/search <关键词>"); break; }
                var hits = TuiJson.Json.parse(api.getRaw("/api/diagnosis/search?q="
                    + java.net.URLEncoder.encode(parts[1], StandardCharsets.UTF_8) + "&limit=8"));
                @SuppressWarnings("unchecked")
                var results = (List<Map<String, Object>>) hits.get("results");
                if (results == null || results.isEmpty()) { TuiTerminal.dim(terminal, "  无匹配诊断记录"); break; }
                TuiTerminal.header(terminal, "诊断历史: " + parts[1]);
                for (var r : results) {
                    var b = new AttributedStringBuilder();
                    b.append("  ").append(TuiJson.str(r, "date"), TuiTheme.fg(TuiTheme.Role.MUTED));
                    b.append("  ").append(TuiJson.str(r, "code"), TuiTheme.fg(TuiTheme.Role.INFO));
                    b.append(" ").append(TuiJson.str(r, "name"), TuiTheme.fg(TuiTheme.Role.TEXT));
                    b.append("  [").append(TuiJson.str(r, "decision"), TuiTheme.fg(TuiTheme.Role.WARNING)).append("]");
                    terminal.writer().println(b.toAnsi());
                }
            }
            case "/inv" -> {
                String path = parts.length >= 2 ? "/api/invalidations?code=" + parts[1] : "/api/invalidations";
                var data = TuiJson.Json.parse(api.getRaw(path));
                @SuppressWarnings("unchecked")
                var tickets = (List<Map<String, Object>>) data.get("tickets");
                if (tickets == null || tickets.isEmpty()) { TuiTerminal.dim(terminal, "  暂无验证单"); break; }
                TuiTerminal.header(terminal, "判断验证账本 (" + data.get("count") + " 条)");
                for (var t : tickets) {
                    var b = new AttributedStringBuilder();
                    b.append("  #").append(TuiJson.str(t, "id"), TuiTheme.fg(TuiTheme.Role.INFO));
                    b.append(" ").append(TuiJson.str(t, "code")).append(" ").append(TuiJson.str(t, "name"));
                    b.append(" [").append(TuiJson.str(t, "decision")).append("]");
                    b.append("  ").append(TuiJson.str(t, "verdict"),
                        "pending".equals(TuiJson.str(t, "verdict"))
                            ? TuiTheme.fg(TuiTheme.Role.WARNING)
                            : TuiTheme.fg(TuiTheme.Role.MUTED));
                    terminal.writer().println(b.toAnsi());
                    TuiTerminal.dim(terminal, "    " + TuiJson.str(t, "invalidation"));
                }
            }
            case "/bt" -> {
                if (parts.length < 4) { TuiTerminal.hint(terminal, "/bt <策略> <起YYYY-MM-DD> <止YYYY-MM-DD>"); break; }
                backtest(parts[1], parts[2], parts[3], terminal);
            }
            case "/val" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/val <代码|名称|简称> — 估值分位/股息率（get_valuation_history）"); break; }
                String[] stock = resolveStock(parts[1], terminal);
                if (stock == null) break;
                var resp = api.postJson("/api/tools/invoke",
                    Map.of("tool", "get_valuation_history", "args", Map.of("code", stock[0])));
                TuiTerminal.header(terminal, "估值证据 " + stock[1] + "(" + stock[0] + ")");
                TuiTerminal.println(terminal, "  " + TuiJson.str(resp, "result").replace("\n", "\n  "));
            }
            case "/memory" -> {
                var path = parts.length >= 2 ? "/api/memory?code=" + java.net.URLEncoder.encode(parts[1], StandardCharsets.UTF_8)
                                             : "/api/memory/stats";
                var data = TuiJson.Json.parse(api.getRaw(path));
                if (parts.length >= 2) {
                    @SuppressWarnings("unchecked")
                    var entries = (List<Map<String, Object>>) data.get("entries");
                    if (entries == null || entries.isEmpty()) { TuiTerminal.dim(terminal, "  该股无复盘记忆"); break; }
                    TuiTerminal.header(terminal, "复盘记忆 " + parts[1] + " (" + entries.size() + " 条)");
                    for (var e : entries) {
                        var b = new AttributedStringBuilder();
                        b.append("  ").append(TuiJson.str(e, "date"), TuiTheme.fg(TuiTheme.Role.MUTED));
                        b.append(" [").append(TuiJson.str(e, "decision"), TuiTheme.fg(TuiTheme.Role.WARNING)).append("]");
                        b.append(" conf=").append(TuiJson.str(e, "confidence"));
                        b.append(TuiMain.DIM + "  收益 " + TuiJson.str(e, "rawReturn") + " · 持仓 " + TuiJson.str(e, "holdingDays") + TuiMain.R);
                        terminal.writer().println(b.toAnsi());
                        TuiTerminal.dim(terminal, "    " + TuiJson.str(e, "reflection").replace("\n", "\n    "));
                    }
                } else {
                    TuiTerminal.header(terminal, "长期记忆统计");
                    TuiTerminal.metric(terminal, "总条数", TuiJson.str(data, "total"));
                    @SuppressWarnings("unchecked")
                    var byType = (Map<String, Object>) data.get("byType");
                    if (byType != null) for (var e : byType.entrySet()) TuiTerminal.metric(terminal, "  " + e.getKey(), String.valueOf(e.getValue()));
                }
            }
            case "/pf" -> {
                var data = TuiJson.Json.parse(api.getRaw("/api/portfolio?account="
                    + java.net.URLEncoder.encode(state.activeAccountId(), StandardCharsets.UTF_8)));
                TuiTerminal.header(terminal, "持仓（" + TuiJson.str(data, "account") + "）");
                TuiTerminal.metric(terminal, "现金", TuiJson.str(data, "cash"));
                TuiTerminal.metric(terminal, "盈亏", TuiJson.str(data, "pnl") + " (" + TuiJson.str(data, "pnlPct") + ")");
                @SuppressWarnings("unchecked")
                var holdings = (List<Map<String, Object>>) data.get("holdings");
                if (holdings == null || holdings.isEmpty()) TuiTerminal.dim(terminal, "  （空仓）");
                else for (var h : holdings) {
                    var b = new AttributedStringBuilder();
                    b.append("  ").append(TuiJson.str(h, "code"), TuiTheme.fg(TuiTheme.Role.INFO));
                    b.append(" ").append(TuiJson.str(h, "name")).append("  ")
                      .append(TuiJson.str(h, "quantity")).append(" 股 @ ").append(TuiJson.str(h, "cost"));
                    terminal.writer().println(b.toAnsi());
                }
            }
            case "/diag" -> {
                if (parts.length < 2) { TuiTerminal.hint(terminal, "/diag <代码|名称|简称> [风格] [quick|light|full] [账户]"); break; }
                String style = parts.length > 2 ? parts[2] : "value";
                // 日常诊断默认 quick（与前端一致——token 1/5、时长 1/3）；回测/正式记录用 light/full
                String mode = parts.length > 3 ? parts[3] : "quick";
                // 账户上下文（第 4 参缺省 local——与 web/chat 同源；长期记忆按账户召回）
                String account = parts.length > 4 ? parts[4] : state.activeAccountId();
                String[] stock = resolveStock(parts[1], terminal);
                if (stock == null) break;
                String code = stock[0], name = stock[1];
                TuiTerminal.dim(terminal, "  诊股 " + name + "(" + code + ") (" + style + "/" + mode
                    + " · 账户 " + account + ") …");
                chatView.streamSSE("/api/analysis/" + code + "/stream?investStyle=" + style
                    + "&mode=" + mode + "&account=" + java.net.URLEncoder.encode(account, StandardCharsets.UTF_8),
                    terminal);
            }
            default -> { }
        }
    }

    private String[] resolveStock(String input, Terminal terminal) throws Exception {
        String s = input.strip();
        if (s.matches("\\d{6}")) return new String[]{s, lookupName(s)};
        var hits = TuiJson.Json.parse(api.getRaw("/api/search?q="
            + java.net.URLEncoder.encode(s, StandardCharsets.UTF_8) + "&limit=8"));
        @SuppressWarnings("unchecked")
        var results = (List<Map<String, Object>>) hits.get("results");
        if (results == null || results.isEmpty()) { TuiTerminal.err(terminal, "未找到股票: " + s); return null; }
        var first = results.get(0);
        String code = TuiJson.str(first, "code"), name = TuiJson.str(first, "name");
        if (results.size() > 1) {
            TuiTerminal.dim(terminal, "  多个匹配 — 已选第一个（/search " + s + " 查看全部）：");
            for (var r : results)
                TuiTerminal.dim(terminal, "    " + TuiJson.str(r, "code") + " " + TuiJson.str(r, "name"));
        }
        return new String[]{code, name};
    }
    private String lookupName(String code) {
        try {
            var hits = TuiJson.Json.parse(api.getRaw("/api/search?q="
                + java.net.URLEncoder.encode(code, StandardCharsets.UTF_8) + "&limit=1"));
            @SuppressWarnings("unchecked")
            var results = (List<Map<String, Object>>) hits.get("results");
            if (results != null && !results.isEmpty()) return TuiJson.str(results.get(0), "name");
        } catch (Exception ignored) { }
        return "";
    }
    private void backtest(String strategy, String start, String end, Terminal terminal) throws Exception {
        Map<String, Object> resp = api.postJson("/api/backtest/jobs",
            Map.of("strategy", strategy, "start", start, "end", end));
        String id = TuiJson.str(resp, "id");
        TuiTerminal.println(terminal, TuiMain.DIM + "  回测 job: " + id + " — 轮询中…" + TuiMain.R);
        for (int i = 0; i < 120; i++) {
            Thread.sleep(10_000);
            var job = TuiJson.Json.parse(api.getRaw("/api/backtest/jobs/" + id));
            String status = TuiJson.str(job, "status");
            if ("completed".equals(status)) {
                @SuppressWarnings("unchecked")
                var result = job.get("result") != null ? (Map<String, Object>) job.get("result") : Map.<String, Object>of();
                @SuppressWarnings("unchecked")
                var metrics = result.get("metrics") != null ? (Map<String, Object>) result.get("metrics") : Map.<String, Object>of();
                TuiTerminal.header(terminal, "回测完成: " + strategy + " " + start + "→" + end);
                TuiTerminal.metric(terminal, "收益", TuiJson.str(metrics, "totalReturn"));
                TuiTerminal.metric(terminal, "年化", TuiJson.str(metrics, "annualizedReturn"));
                TuiTerminal.metric(terminal, "回撤", TuiJson.str(metrics, "maxDrawdown"));
                TuiTerminal.metric(terminal, "夏普", TuiJson.str(metrics, "sharpe"));
                TuiTerminal.metric(terminal, "胜率", TuiJson.str(metrics, "winRate"));
                TuiTerminal.metric(terminal, "交易数", TuiJson.str(metrics, "totalTrades"));
                return;
            }
            if ("failed".equals(status)) {
                TuiTerminal.println(terminal, TuiMain.RED + "  回测失败: " + TuiJson.str(job, "error") + TuiMain.R);
                return;
            }
            TuiTerminal.print(terminal, TuiMain.DIM + "." + TuiMain.R);
        }
        TuiTerminal.println(terminal, TuiMain.YELLOW + "  轮询超时 — job " + id + " 仍在后台" + TuiMain.R);
    }
}
