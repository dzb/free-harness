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

/** 命令组：SYSTEM（B5d 分区路由）。 */
final class TuiSystemCommands implements TuiCommandGroup {

    private final TuiApiClient api;
    private final TuiSessionState state;
    private final TuiChatView chatView;
    private final TuiApprovalView approvals;

    TuiSystemCommands(TuiApiClient api, TuiSessionState state, TuiChatView chatView,
            TuiApprovalView approvals) {
        this.api = api;
        this.state = state;
        this.chatView = chatView;
        this.approvals = approvals;
    }

    @Override public Set<String> commands() {
        return Set.of("/h", "/health", "/help", "/metrics", "/roles", "/status", "/tools", "/trace");
    }

    @Override public void handle(String[] parts, Terminal terminal) throws Exception {
        switch (parts[0]) {
            case "/help", "/h" -> help(terminal);
            case "/tools" -> toolsFace(terminal);
            case "/trace" -> traceCommand(parts, terminal);
            case "/roles" -> roles(terminal);
            case "/metrics" -> metrics(terminal);
            case "/health" -> {
                var data = TuiJson.Json.parse(api.getRaw("/api/data/readiness"));
                @SuppressWarnings("unchecked")
                var summary = (Map<String, Object>) data.get("summary");
                if (summary == null) { TuiTerminal.dim(terminal, "  readiness 无 summary"); break; }
                int total = Integer.parseInt(TuiJson.str(summary, "totalStocks").isEmpty() ? "0" : TuiJson.str(summary, "totalStocks"));
                TuiTerminal.header(terminal, "数据就绪（universe " + total + " 只）");
                TuiTerminal.row(terminal, "K线有数据", TuiJson.str(summary, "klineHasData"), total);
                TuiTerminal.row(terminal, "K线≥120根", TuiJson.str(summary, "klineEnough120"), total);
                TuiTerminal.row(terminal, "K线新鲜", TuiJson.str(summary, "klineFresh"), total);
                TuiTerminal.row(terminal, "财务有数据", TuiJson.str(summary, "fundHasData"), total);
                TuiTerminal.row(terminal, "新闻有数据", TuiJson.str(summary, "newsHasData"), total);
                TuiTerminal.row(terminal, "新闻新鲜", TuiJson.str(summary, "newsFresh"), total);
                TuiTerminal.row(terminal, "资金流有数据", TuiJson.str(summary, "flowHasData"), total);
                TuiTerminal.row(terminal, "板块热度就绪", TuiJson.str(summary, "sectorHeatReady"), total);
                TuiTerminal.row(terminal, "五维全就绪", TuiJson.str(summary, "allFiveReady"), total);
            }
            case "/status" -> statusCommand(terminal);
            default -> { }
        }
    }

    record ReadinessIssue(String code, String name, String reason) {}

    private void toolsFace(Terminal terminal) throws Exception {
        var data = TuiJson.Json.parse(api.getRaw("/api/tools"));
        @SuppressWarnings("unchecked")
        var abilities = (List<Map<String, Object>>) data.get("abilities");
        if (abilities == null || abilities.isEmpty()) { TuiTerminal.dim(terminal, "  工具面为空"); return; }
        TuiTerminal.header(terminal, "agent 工具面（" + abilities.size() + " abilities）");
        for (var a : abilities) {
            var b = new AttributedStringBuilder();
            b.append("  ").append(TuiJson.str(a, "title"), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append(TuiMain.DIM + " (" + TuiJson.str(a, "id") + ")" + TuiMain.R);
            terminal.writer().println(b.toAnsi());
            TuiTerminal.dim(terminal, "    " + TuiJson.str(a, "whenToUse"));
            if (a.get("tools") instanceof List<?> tools)
                for (var t : tools) {
                    String tn = String.valueOf((t instanceof Map<?, ?> tm) ? tm.get("name") : t);
                    String td = (t instanceof Map<?, ?> tm) ? String.valueOf(tm.get("description")) : "";
                    var tb = new AttributedStringBuilder();
                    tb.append("    ").append(tn, TuiTheme.fg(TuiTheme.Role.ACCENT));
                    if (td.length() > 90) td = td.substring(0, 90) + "…";
                    tb.append(TuiMain.DIM + "  " + td + TuiMain.R);
                    terminal.writer().println(tb.toAnsi());
                }
        }
    }
    private void roles(Terminal terminal) throws Exception {
        var data = TuiJson.Json.parse(api.getRaw("/api/roles"));
        @SuppressWarnings("unchecked")
        var roles = (List<Map<String, Object>>) data.get("roles");
        if (roles == null || roles.isEmpty()) { TuiTerminal.dim(terminal, "  角色目录为空"); return; }
        TuiTerminal.header(terminal, "诊断角色（" + roles.size() + "）— id / prompt 身份 / 职责 / 权限");
        String lastRight = "";
        for (var r : roles) {
            String right = TuiJson.str(r, "right");
            String rightKey = right.contains("：") ? right.substring(0, right.indexOf("：")) : right;
            if (!rightKey.equals(lastRight)) {
                TuiTerminal.dim(terminal, "  ── " + right + " ──");
                lastRight = rightKey;
            }
            var b = new AttributedStringBuilder();
            b.append("  ").append(TuiJson.str(r, "id"), TuiTheme.fg(TuiTheme.Role.INFO));
            b.append("  ").append(TuiJson.str(r, "displayName"), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append(TuiMain.DIM + " (" + TuiJson.str(r, "identity") + ")" + TuiMain.R);
            terminal.writer().println(b.toAnsi());
            TuiTerminal.dim(terminal, "      " + TuiJson.str(r, "duty"));
        }
        TuiTerminal.dim(terminal, "  铁律：manager 质询无决策 · PM 决策无工具");
    }
    private void metrics(Terminal terminal) throws Exception {
        var data = TuiJson.Json.parse(api.getRaw("/api/metrics"));
        TuiTerminal.header(terminal, "运行观测");
        @SuppressWarnings("unchecked")
        var llm = (Map<String, Object>) data.get("llm");
        if (llm != null) {
            var hitPct = llm.get("cacheHitPercent");
            if (hitPct != null && !"‑1".equals(String.valueOf(hitPct)) && !"-1".equals(String.valueOf(hitPct))) {
                var b = new AttributedStringBuilder();
                b.append("  prompt-cache 命中率: ", TuiTheme.fg(TuiTheme.Role.MUTED));
                int pct = ((Number) hitPct).intValue();
                b.append(pct + "%", TuiTheme.fg(pct >= 80 ? TuiTheme.Role.SUCCESS : pct >= 50 ? TuiTheme.Role.WARNING : TuiTheme.Role.ERROR));
                terminal.writer().println(b.toAnsi());
                TuiTerminal.dim(terminal, "    基准：直连官方 ≥80%——显著回落即 prompt 前缀被改动破坏");
            }
            TuiTerminal.metric(terminal, "cache tokens", TuiJson.str(llm, "cacheHitTokens"));
            TuiTerminal.metric(terminal, "prompt tokens", TuiJson.str(llm, "promptTokens"));
            TuiTerminal.metric(terminal, "估算成本", TuiJson.str(llm, "estimatedCost"));
        }
        Object hitRate = data.get("llmCacheHitRate");
        if (hitRate != null) TuiTerminal.metric(terminal, "llmCacheHitRate", String.valueOf(hitRate));
    }
    private void traceCommand(String[] parts, Terminal terminal) {
        String arg = parts.length > 1 ? parts[1].strip().toLowerCase() : "";
        if (arg.equals("on") || arg.equals("off")) {
            state.setTraceExpanded(arg.equals("on"));
            try {
                api.postJson("/api/settings/tui", Map.of("traceExpanded", state.traceExpanded()));
                TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 工具调用实时展开："
                    + (state.traceExpanded() ? "开" : "关（默认折叠）") + " · 已记住" + TuiMain.R);
            } catch (Exception e) {
                TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 工具调用实时展开："
                    + (state.traceExpanded() ? "开" : "关（默认折叠）") + TuiMain.R);
                TuiTerminal.dim(terminal, "  偏好保存失败（本次会话仍生效）: " + e.getMessage());
            }
            return;
        }
        if (!arg.isEmpty()) { TuiTerminal.hint(terminal, "/trace | /trace on|off"); return; }
        TuiTerminal.println(terminal, "  当前：工具轨迹" + (state.traceExpanded() ? "实时展开" : "默认折叠"));
        if (state.lastToolTrace().isEmpty()) { TuiTerminal.dim(terminal, "  上一轮没有工具调用"); return; }
        TuiTerminal.header(terminal, "上一轮工具轨迹（" + state.turnToolCount() + " 次）");
        for (String entry : state.lastToolTrace()) {
            TuiTerminal.println(terminal, TuiTheme.BODY + "  " + entry.replace("\n", "\n  ") + TuiMain.R);
        }
        TuiTerminal.dim(terminal, "  提示: /trace on 可让之后的工具调用实时展开");
    }
    void statusCommand(Terminal terminal) throws Exception {
        Map<String, Object> st;
        try {
            st = TuiJson.Json.parse(api.getRaw("/api/setup"));
        } catch (Exception e) {
            TuiTerminal.err(terminal, "设置状态不可读：" + e.getMessage());
            return;
        }
        TuiTerminal.header(terminal, "配置状态");
        Map<?, ?> llm = st.get("llm") instanceof Map<?, ?> m ? m : Map.of();
        TuiTerminal.println(terminal, "  LLM    : " + (Boolean.TRUE.equals(llm.get("configured"))
            ? "已配置 " + llm.get("masked") + " · provider " + llm.get("providerId")
                + " · " + llm.get("fastModel") + " / " + llm.get("deepModel")
                + " · 网关 " + llm.get("baseUrl")
            : "未配置（对话/诊断会提示，其它功能照常）"));

        Map<?, ?> search = st.get("search") instanceof Map<?, ?> m ? m : Map.of();
        Map<?, ?> web = st.get("webTools") instanceof Map<?, ?> m ? m : Map.of();
        Object effective = search.get("effective");
        TuiTerminal.println(terminal, "  联网   : " + (Boolean.TRUE.equals(web.get("enabled")) ? "开" : "关")
            + " · 后端链 " + search.get("backends")
            + " · 生效 " + effective
            + (Boolean.TRUE.equals(search.get("configured"))
                ? " · 搜索 key " + search.get("masked") : " · 未配置搜索密钥（只走 DDG 兜底）"));

        try {
            var boot = TuiJson.Json.parse(api.getRaw("/api/boot/status"));
            TuiTerminal.println(terminal, "  数据   : " + TuiTerminal.statusLine(boot, TuiTerminal.barWidth(terminal, 8), ""));
            printReadinessIssues(terminal, boot);
        } catch (Exception e) {
            TuiTerminal.println(terminal, "  数据   : 状态不可读（" + e.getMessage() + "）");
        }
    }
    private void help(Terminal t) {
        TuiTerminal.header(t, "命令");
        record Item(String group, String cmd, String desc) {}
        var items = java.util.List.of(
            new Item("研究", "/diag <代码|名称> [quick|light|full]",
                "流式诊股（默认 quick；支持中文名/简称/风格/账户，含关键因子与失效条件）"),
            new Item("研究", "/val <代码|名称|简称>", "估值证据（PE/PB 分位/股息率）"),
            new Item("研究", "/inv [code]", "判断验证账本"),
            new Item("研究", "/bt <策略> <起> <止>", "提交回测 job"),
            new Item("研究", "/search <关键词>", "诊断历史全文搜索"),
            new Item("研究", "/alerts", "价格预警"),
            new Item("研究", "/pf", "持仓概要"),
            new Item("研究", "/memory [code]", "复盘记忆/长期记忆统计"),
            new Item("研究", "/roles", "诊断角色目录（14 角色）"),
            new Item("研究", "/metrics", "运行观测（缓存命中率/token）"),
            new Item("研究", "/health", "数据就绪（readiness 五维）"),
            new Item("数据", "/backfill <code> [since]",
                "显式补数（异步）：日线+基本面补到 since（缺省按统一窗口）"),
            new Item("数据", "/coverage [code]", "数据覆盖与缺口摘要（最早/最新/覆盖数/缺口段）"),
            new Item("设置", "/setup",
                "设置与数据准备：LLM 供应商/模型 → 联网（可选）→ 生效状态"),
            new Item("设置", "/theme [id]", "切换 TUI 主题（opencode/classic/midnight；记住偏好）"),
            new Item("设置", "/key llm|search", "改密钥（掩码输入，保存即热生效）"),
            new Item("设置", "/web on|off", "打开/关闭联网搜索"),
            new Item("账号", "/accounts", "列出本地账号（* 为当前；自选/持仓/盈亏各自独立）"),
            new Item("设置", "/approvals", "查看并处理当前会话挂起的工具审批"),
            new Item("设置", "/mode [ask|auto|readonly]", "会话审批模式（auto 只自动放行可逆写；readonly 禁写）"),
            new Item("账号", "/account <id>", "切换当前账号；pf/chat/diag 自动使用当前账号"),
            new Item("设置", "/status", "脱敏查看 LLM / 联网 / 数据就绪度"),
            new Item("设置", "/trace [on|off]",
                "查看上一轮工具轨迹；on/off 切换实时展开（默认折叠，记住偏好）"),
            new Item("资金面", "/margin [N] [code]", "两融余额/融资净买入趋势；给 code 查个股明细"),
            new Item("资金面", "/north [N]", "北向成交额与 N 大活跃股（净流入已停止披露，仅活跃度）"),
            new Item("设置", "/tools", "agent 工具面（按 ability 分组）"),
            new Item("会话", "/new", "新建会话"),
            new Item("会话", "/sessions", "会话列表（● = 当前）"),
            new Item("会话", "/switch <序号|id前缀>", "切换会话"),
            new Item("会话", "/attach <路径>", "上传附件（报告/截图，随下一条消息发出）"),
            new Item("会话", "/stop", "停止当前会话的运行（服务端真正中断，不只是关闭流）"),
            new Item("会话", "/notices", "程序通知：列表 / read [id] / clear（列表不自动已读）"),
            new Item("设置", "/help, /h", "命令与参数帮助"),
            new Item("会话", "/quit", "退出"));

        int col = 0;
        for (var it : items) col = Math.max(col, TuiMarkdownRenderer.displayWidth(it.cmd()));
        // 命令列封顶，避免一个超长用法把所有说明推到屏幕很右侧
        col = Math.min(col, 36);
        String group = "";
        for (var it : items) {
            if (!it.group().equals(group)) {
                group = it.group();
                TuiTerminal.println(t, "");
                TuiTerminal.println(t, new AttributedStringBuilder().append("  " + group,
                    TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            }
            var b = new AttributedStringBuilder();
            b.append("    " + it.cmd(), TuiTheme.fg(TuiTheme.Role.PRIMARY));
            int pad = Math.max(2, col - TuiMarkdownRenderer.displayWidth(it.cmd()) + 2);
            b.append(" ".repeat(pad) + it.desc(), TuiTheme.fg(TuiTheme.Role.MUTED));
            t.writer().println(b.toAnsi());
        }
        TuiTerminal.dim(t, "\n  直接输入文字 = 对话（工具循环 + 审批）");
        TuiTerminal.dim(t, "  Ctrl-J 换行 · Enter 发送 · ↑/↓ 历史 · Tab 补全\n");
    }
    static List<ReadinessIssue> readinessIssues(Map<String, Object> status) {
        var out = new ArrayList<ReadinessIssue>();
        Object raw = status != null ? status.get("watchlist") : null;
        if (!(raw instanceof List<?> rows)) return out;
        for (Object o : rows) {
            if (!(o instanceof Map<?, ?> row)) continue;
            if (Boolean.TRUE.equals(row.get("skipped"))) continue;
            boolean kline = Boolean.TRUE.equals(row.get("klineReady"));
            boolean fund = Boolean.TRUE.equals(row.get("fundamentalsReady"));
            if (kline && fund) continue;
            String reason = row.get("notReadyReason") != null
                ? String.valueOf(row.get("notReadyReason")) : "";
            if (reason.isBlank()) {
                var parts = new ArrayList<String>();
                if (!kline) parts.add("日线未就绪");
                if (!fund) parts.add("财报未就绪");
                reason = String.join("；", parts);
            }
            out.add(new ReadinessIssue(
                row.get("code") != null ? String.valueOf(row.get("code")) : "",
                row.get("name") != null ? String.valueOf(row.get("name")) : "",
                reason));
        }
        return out;
    }
    void printReadinessIssues(Terminal terminal, Map<String, Object> status) {
        var issues = readinessIssues(status);
        int shown = Math.min(issues.size(), 8);
        for (int i = 0; i < shown; i++) {
            var issue = issues.get(i);
            var b = new AttributedStringBuilder();
            b.append("  ! ", TuiTheme.fg(TuiTheme.Role.WARNING));
            b.append(issue.code(), TuiTheme.fg(TuiTheme.Role.INFO));
            b.append(" ").append(issue.name(), TuiTheme.fg(TuiTheme.Role.TEXT));
            b.append("  ").append(issue.reason(), TuiTheme.fg(TuiTheme.Role.MUTED));
            terminal.writer().println(b.toAnsi());
        }
        if (issues.size() > shown) {
            TuiTerminal.dim(terminal, "  … 另有 " + (issues.size() - shown) + " 只未就绪");
        }
    }
    private Map<String, Object> fetchBootStatus() {
        try {
            return TuiJson.Json.parse(api.getRaw("/api/boot/status"));
        } catch (Exception e) {
            return null;   // 状态读不到不影响进界面
        }
    }
    static boolean allWatchlistNotReady(Map<String, Object> st) {
        Object raw = st.get("watchlist");
        if (!(raw instanceof List<?> list) || list.isEmpty()) return false;
        for (Object o : list) {
            if (o instanceof Map<?, ?> m
                    && Boolean.TRUE.equals(m.get("klineReady"))) return false;
        }
        return true;
    }
    void showStartupStatus(Terminal terminal) {
        Map<String, Object> st = fetchBootStatus();
        if (st == null) return;
        // 后端刚通过 health 时，K线/财报 store 可能还在预热：稍等再判，
        // 避免把“刚启动的几秒”误报成“数据仍在准备”。
        for (int i = 0; i < 12 && !Boolean.TRUE.equals(st.get("ready"))
                && allWatchlistNotReady(st); i++) {
            try { Thread.sleep(250L); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            st = fetchBootStatus();
            if (st == null) return;
        }
        if (Boolean.TRUE.equals(st.get("ready"))) {
            TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 数据就绪" + TuiMain.R);
            return;
        }
        TuiTerminal.println(terminal, TuiTerminal.statusLine(st, TuiTerminal.barWidth(terminal, 4), "  "));
        printReadinessIssues(terminal, st);
        TuiTerminal.hint(terminal, "数据仍在准备 — 输入 /setup 查看进度或配置密钥");
    }
}
