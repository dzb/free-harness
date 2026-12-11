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

/** 命令组：DATA（B5d 分区路由）。 */
final class TuiDataCommands implements TuiCommandGroup {

    private final TuiApiClient api;
    private final TuiSessionState state;
    private final TuiChatView chatView;
    private final TuiApprovalView approvals;

    TuiDataCommands(TuiApiClient api, TuiSessionState state, TuiChatView chatView,
            TuiApprovalView approvals) {
        this.api = api;
        this.state = state;
        this.chatView = chatView;
        this.approvals = approvals;
    }

    @Override public Set<String> commands() {
        return Set.of("/backfill", "/coverage", "/margin", "/north");
    }

    @Override public void handle(String[] parts, Terminal terminal) throws Exception {
        switch (parts[0]) {
            case "/margin" -> marginCommand(parts, terminal);
            case "/north" -> northCommand(parts, terminal);
            case "/backfill" -> backfillCommand(parts, terminal);
            case "/coverage" -> coverageCommand(parts, terminal);
            default -> { }
        }
    }

    private void backfillCommand(String[] parts, Terminal terminal) throws Exception {
        String code = parts.length > 1 ? parts[1].strip() : "";
        if (!code.matches("(?<!\\d)\\d{6}(?!\\d)")) {
            TuiTerminal.hint(terminal, "用法: /backfill <6 位代码> [since YYYY-MM-DD]");
            return;
        }
        String since = parts.length > 2 ? parts[2].strip() : "";
        if (!since.isEmpty() && !since.matches("\\d{4}-\\d{2}-\\d{2}")) {
            TuiTerminal.hint(terminal, "since 需为 YYYY-MM-DD（例如 2015-01-01）");
            return;
        }
        String path = "/api/data/backfill?codes=" + code + "&phases=kline_daily,fundamentals"
            + (since.isEmpty() ? "" : "&since=" + since);
        try {
            var resp = api.postJsonRaw(path);
            if (resp.statusCode() != 200) {
                TuiTerminal.err(terminal, "补数启动失败: HTTP " + resp.statusCode() + " " + TuiJson.brief(resp.body()));
                return;
            }
            TuiTerminal.println(terminal, TuiMain.GREEN + "  ✓ 补数任务已启动（" + code
                + (since.isEmpty() ? "，since 用默认窗口" : "，since " + since) + "）" + TuiMain.R);
            TuiTerminal.dim(terminal, "  异步执行；进度: /coverage " + code + "　或 GET /api/data/backfill/progress");
        } catch (Exception e) {
            TuiTerminal.err(terminal, "补数启动失败: " + e.getMessage());
        }
    }
    private void coverageCommand(String[] parts, Terminal terminal) throws Exception {
        String code = parts.length > 1 ? parts[1].strip() : "";
        String path = "/api/data/coverage" + (code.isEmpty() ? "" : "?code=" + code);
        try {
            var data = TuiJson.Json.parse(api.getRaw(path, 20));
            TuiTerminal.header(terminal, code.isEmpty() ? "全市场数据覆盖" : "数据覆盖 " + code);
            for (String topic : List.of("kline", "fundamentals", "news", "fundflow", "announcements")) {
                if (!(data.get(topic) instanceof Map<?, ?> m)) continue;
                var sb = new StringBuilder("  ").append(TuiJson.pad(topic, 14)).append(": ");
                sb.append("最早 ").append(m.get("earliest") != null ? m.get("earliest") : "—")
                  .append(" · 最新 ").append(m.get("latest") != null ? m.get("latest") : "—");
                if (m.get("covered") != null) {
                    sb.append(" · 覆盖 ").append(m.get("covered")).append("/").append(m.get("total"));
                }
                if (m.get("gaps") instanceof Map<?, ?> g && g.get("total") != null) {
                    sb.append(" · 缺口 ").append(g.get("total"));
                }
                if (m.get("note") != null) sb.append("（").append(m.get("note")).append("）");
                TuiTerminal.println(terminal, sb.toString());
            }
            // 单码时把缺口段也列出来（最多 5 段）
            if (!code.isEmpty() && data.get("kline") instanceof Map<?, ?> k
                && k.get("gaps") instanceof Map<?, ?> g && g.get("segments") instanceof List<?> segs) {
                for (Object o : segs.stream().limit(5).toList()) {
                    if (o instanceof Map<?, ?> seg && seg.get("from") != null) {
                        TuiTerminal.dim(terminal, "  缺口段: " + seg.get("from") + " → " + seg.get("to"));
                    } else if (o instanceof Map<?, ?> seg && seg.get("note") != null) {
                        TuiTerminal.dim(terminal, "  " + seg.get("note"));
                    }
                }
            }
        } catch (Exception e) {
            TuiTerminal.err(terminal, "覆盖查询失败：" + e.getMessage());
        }
    }
    private void marginCommand(String[] parts, Terminal terminal) throws Exception {
        int periods = 10;
        String code = null;
        if (parts.length > 1) {
            try { periods = Integer.parseInt(parts[1].strip()); } catch (Exception ignored) { }
            if (parts.length > 2) code = parts[2].strip();
        }
        periods = Math.max(3, Math.min(30, periods));
        String url = "/api/margin?periods=" + periods
            + (code != null && code.matches("\\d{6}") ? "&code=" + code : "");
        Map<String, Object> st;
        try { st = TuiJson.Json.parse(api.getRaw(url)); }
        catch (Exception e) { TuiTerminal.err(terminal, "两融数据不可读：" + e.getMessage()); return; }
        if (st.get("error") != null) { TuiTerminal.err(terminal, "两融数据不可用：" + st.get("error")); return; }
        TuiTerminal.header(terminal, code == null ? "两融 · 沪深两市（T+1）" : "两融 · " + code);
        Map<?, ?> latest = st.get("latest") instanceof Map<?, ?> m ? m : Map.of();
        if (latest.isEmpty()) { TuiTerminal.dim(terminal, "  源端暂无两融数据"); return; }
        int W = TuiMarkdownRenderer.terminalWidth(terminal);
        String balance = TuiJson.fmtYi(TuiJson.dbl(latest.get("financingBalanceYi")));
        String total = TuiJson.fmtYi(TuiJson.dbl(latest.get("totalBalanceYi")));
        String net = TuiJson.signedYi(TuiJson.dbl(latest.get("financingNetYi")));
        String date = TuiJson.strMap(latest, "date");
        String pct = latest.get("financingBalancePct") != null
            ? String.format("%.3f%%", TuiJson.dbl(latest.get("financingBalancePct"))) : null;

        if (W >= 44) {
            var b1 = new AttributedStringBuilder();
            b1.append("  融资余额 ", TuiTheme.fg(TuiTheme.Role.MUTED));
            b1.append(balance, TuiTheme.bold(TuiTheme.Role.STRONG));
            b1.append(" 亿   两融余额 ", TuiTheme.fg(TuiTheme.Role.MUTED));
            b1.append(total, TuiTheme.fg(TuiTheme.Role.TEXT));
            b1.append(" 亿", TuiTheme.fg(TuiTheme.Role.MUTED));
            TuiTerminal.println(terminal, b1.toAnsi());
            var b2 = new AttributedStringBuilder();
            if (pct != null) {
                b2.append("  占流通 " + pct + " · ", TuiTheme.fg(TuiTheme.Role.MUTED));
            }
            b2.append("当日净买入 ", TuiTheme.fg(TuiTheme.Role.MUTED));
            b2.append(net, TuiTheme.bold(TuiJson.dbl(latest.get("financingNetYi")) >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
            b2.append(" 亿 · " + date, TuiTheme.fg(TuiTheme.Role.MUTED));
            TuiTerminal.println(terminal, b2.toAnsi());
        } else {
            TuiTerminal.println(terminal, TuiJson.metricLine("融资余额", balance, "亿", TuiTheme.Role.STRONG, true));
            TuiTerminal.println(terminal, TuiJson.metricLine("两融余额", total, "亿", TuiTheme.Role.TEXT, false));
            if (pct != null) TuiTerminal.println(terminal, TuiJson.metricLine("占流通", pct, null, TuiTheme.Role.TEXT, false));
            TuiTheme.Role netColor = TuiJson.dbl(latest.get("financingNetYi")) >= 0
            ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR;
            if (W >= 40) {
                TuiTerminal.println(terminal, TuiJson.metricLine("当日净买入", net, "亿 · " + date, netColor, true));
            } else {
                TuiTerminal.println(terminal, TuiJson.metricLine("当日净买入", net, "亿", netColor, true));
                TuiTerminal.println(terminal, TuiJson.metricLine("日期", date, null, TuiTheme.Role.MUTED, false));
            }
        }

        Map<?, ?> change = st.get("change") instanceof Map<?, ?> m ? m : Map.of();
        if (!change.isEmpty()) {
            String d1 = TuiJson.signedYi(TuiJson.dbl(change.get("d1BalanceYi")));
            String d5 = TuiJson.signedYi(TuiJson.dbl(change.get("d5NetYi")));
            String d10 = TuiJson.signedYi(TuiJson.dbl(change.get("d10NetYi")));
            if (W >= 62) {
                var c = new AttributedStringBuilder();
                c.append("  1日 " + d1 + " 亿 · 5日净买入 " + d5 + " 亿 · 10日净买入 " + d10 + " 亿",
                    TuiTheme.fg(TuiTheme.Role.TEXT));
                TuiTerminal.println(terminal, c.toAnsi());
            } else if (W >= 40) {
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  1日 " + d1 + " 亿 · 5日 " + d5 + " 亿",
                        TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  10日 " + d10 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
            } else {
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  1日 " + d1 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  5日 " + d5 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  10日 " + d10 + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
            }
        }

        @SuppressWarnings("unchecked")
        var history = st.get("history") instanceof List<?> l ? l : List.of();
        var points = new java.util.ArrayList<Map<?, ?>>();
        for (Object o : history) if (o instanceof Map<?, ?> m) points.add(m);
        java.util.Collections.reverse(points);   // 左旧右新
        int shown = Math.min(points.size(), 12);
        if (shown > 0) {
            TuiTerminal.println(terminal, "");
            TuiTerminal.println(terminal, new AttributedStringBuilder()
                .append("  融资净买入（亿，左旧右新）", TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            double maxAbs = 0;
            for (int i = points.size() - shown; i < points.size(); i++) {
                maxAbs = Math.max(maxAbs, Math.abs(TuiJson.dbl(points.get(i).get("financingNetYi"))));
            }
            int barWidth = Math.max(0, Math.min(26, W - 20));
            for (int i = points.size() - shown; i < points.size(); i++) {
                var p = points.get(i);
                double v = TuiJson.dbl(p.get("financingNetYi"));
                var row = new AttributedStringBuilder();
                row.append("  " + TuiJson.strMap(p, "date").substring(5), TuiTheme.fg(TuiTheme.Role.MUTED));
                row.append(String.format(" %+8.2f  ", v),
                    TuiTheme.fg(v >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
                if (barWidth > 0) {
                    int len = maxAbs <= 0 ? 0 : (int) Math.round(Math.abs(v) / maxAbs * barWidth);
                    row.append("█".repeat(Math.max(v == 0 ? 0 : 1, len)),
                        TuiTheme.fg(v >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
                }
                TuiTerminal.println(terminal, row.toAnsi());
            }
            if (points.size() >= 2) {
                var spark = new java.util.ArrayList<Double>();
                for (var p : points) spark.add(TuiJson.dbl(p.get("financingBalanceYi")));
                double min = spark.stream().mapToDouble(Double::doubleValue).min().orElse(0);
                double max = spark.stream().mapToDouble(Double::doubleValue).max().orElse(0);
                if (W >= 34) {
                    int maxSpark = Math.max(4, Math.min(spark.size(), W - 22));
                    var tail = spark.subList(spark.size() - maxSpark, spark.size());
                    TuiTerminal.println(terminal, new AttributedStringBuilder()
                        .append("  余额趋势 " + TuiJson.sparkline(tail) + "  ", TuiTheme.fg(TuiTheme.Role.TEXT))
                        .append(String.format("%.0f–%.0f 亿", min, max),
                            TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
                } else {
                    TuiTerminal.println(terminal, new AttributedStringBuilder()
                        .append(String.format("  余额 %.0f→%.0f 亿", spark.get(0), spark.get(spark.size() - 1)),
                            TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                }
            }
            for (String line : TuiMarkdownRenderer.wrapStyledMarkdown(
                "口径：交易所 T+1 汇总；净买入=融资买入-融资偿还，余额变化含其他调整。",
                Math.max(16, W - 2), false)) {
                TuiTerminal.println(terminal, "  " + line);
            }
        }
    }
    private void northCommand(String[] parts, Terminal terminal) throws Exception {
        int top = 10;
        if (parts.length > 1) {
            try { top = Integer.parseInt(parts[1].strip()); } catch (Exception ignored) { }
        }
        top = Math.max(3, Math.min(20, top));
        Map<String, Object> st;
        try { st = TuiJson.Json.parse(api.getRaw("/api/northbound?top=" + top)); }
        catch (Exception e) { TuiTerminal.err(terminal, "北向数据不可读：" + e.getMessage()); return; }
        if (st.get("error") != null) { TuiTerminal.err(terminal, "北向数据不可用：" + st.get("error")); return; }
        int W = TuiMarkdownRenderer.terminalWidth(terminal);
        TuiTerminal.header(terminal, "北向 · 成交口径（沪股通+深股通）");
        String note = TuiJson.str(st, "note");
        var noteLines = TuiMarkdownRenderer.wrapStyledMarkdown(note, Math.max(16, W - 6), false);
        for (int i = 0; i < noteLines.size(); i++) {
            TuiTerminal.println(terminal, i == 0
                ? "  ⚠ " + noteLines.get(i) : "    " + noteLines.get(i));
        }

        Map<?, ?> turnover = st.get("turnover") instanceof Map<?, ?> m ? m : Map.of();
        if (!turnover.isEmpty()) {
            String date = TuiJson.strMap(turnover, "date");
            String total = TuiJson.fmtYi(TuiJson.dbl(turnover.get("totalYi")));
            String sh = TuiJson.fmtYi(TuiJson.dbl(turnover.get("shYi")));
            String sz = TuiJson.fmtYi(TuiJson.dbl(turnover.get("szYi")));
            String deals = String.format("%,d", (long) TuiJson.dbl(turnover.get("totalDeals")));
            if (W >= 56) {
                var b = new AttributedStringBuilder();
                b.append("  " + date + " 成交 ", TuiTheme.fg(TuiTheme.Role.MUTED));
                b.append(total + " 亿", TuiTheme.bold(TuiTheme.Role.STRONG));
                b.append("   沪 " + sh + " / 深 " + sz + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT));
                b.append("   " + deals + " 笔", TuiTheme.fg(TuiTheme.Role.MUTED));
                TuiTerminal.println(terminal, b.toAnsi());
            } else if (W >= 50) {
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  " + date + " 成交 ", TuiTheme.fg(TuiTheme.Role.MUTED))
                    .append(total + " 亿", TuiTheme.bold(TuiTheme.Role.STRONG)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  沪 " + sh + " / 深 " + sz + " 亿 · " + deals + " 笔",
                        TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
            } else {
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  " + date + " 成交 " + total + " 亿",
                        TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  沪 " + sh + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  深 " + sz + " 亿", TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                TuiTerminal.println(terminal, new AttributedStringBuilder()
                    .append("  " + deals + " 笔", TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            }
        }
        @SuppressWarnings("unchecked")
        var rows = st.get("top") instanceof List<?> l ? l : List.of();
        if (!rows.isEmpty()) {
            TuiTerminal.println(terminal, "");
            TuiTerminal.println(terminal, new AttributedStringBuilder()
                .append("  活跃股（按成交额，亿）", TuiTheme.fg(TuiTheme.Role.MUTED)).toAnsi());
            double max = 0;
            for (Object o : rows) if (o instanceof Map<?, ?> m) max = Math.max(max, TuiJson.dbl(m.get("turnoverYi")));
            int i = 1;
            for (Object o : rows) {
                if (!(o instanceof Map<?, ?> m)) continue;
                double amt = TuiJson.dbl(m.get("turnoverYi"));
                String name = TuiJson.strMap(m, "name");
                String channel = TuiJson.strMap(m, "channel");
                double ch = TuiJson.dbl(m.get("changePct"));
                if (W >= 64) {
                    int barWidth = Math.max(4, Math.min(20, W - 54));
                    var b = new AttributedStringBuilder();
                    b.append(String.format("  %2d ", i++), TuiTheme.fg(TuiTheme.Role.MUTED));
                    b.append(TuiJson.padDisplay(name, 12), TuiTheme.fg(TuiTheme.Role.TEXT));
                    b.append(" " + channel + " ", TuiTheme.fg(TuiTheme.Role.MUTED));
                    b.append(String.format("%6.2f", amt), TuiTheme.fg(TuiTheme.Role.TEXT));
                    int len = max <= 0 ? 0 : (int) Math.round(amt / max * barWidth);
                    b.append("  " + "█".repeat(Math.max(amt > 0 ? 1 : 0, len)),
                        TuiTheme.fg(TuiTheme.Role.PRIMARY));
                    if (m.get("mutualRatio") != null) {
                        b.append(String.format("  占比 %.1f%%", TuiJson.dbl(m.get("mutualRatio"))),
                            TuiTheme.fg(TuiTheme.Role.MUTED));
                    }
                    b.append(String.format("  %+.2f%%", ch),
                        TuiTheme.fg(ch >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
                    TuiTerminal.println(terminal, b.toAnsi());
                } else if (W >= 40) {
                    var b1 = new AttributedStringBuilder();
                    b1.append(String.format("  %2d ", i++), TuiTheme.fg(TuiTheme.Role.MUTED));
                    b1.append(name, TuiTheme.fg(TuiTheme.Role.TEXT));
                    b1.append("  " + channel + "  " + String.format("%.2f", amt) + " 亿",
                        TuiTheme.fg(TuiTheme.Role.MUTED));
                    b1.append(String.format("  %+.2f%%", ch),
                        TuiTheme.fg(ch >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR));
                    TuiTerminal.println(terminal, b1.toAnsi());
                    int barWidth = Math.max(4, Math.min(16, W - 24));
                    var b2 = new AttributedStringBuilder();
                    int len = max <= 0 ? 0 : (int) Math.round(amt / max * barWidth);
                    b2.append("      " + "█".repeat(Math.max(amt > 0 ? 1 : 0, len)),
                        TuiTheme.fg(TuiTheme.Role.PRIMARY));
                    if (m.get("mutualRatio") != null) {
                        b2.append(String.format("  占比 %.1f%%", TuiJson.dbl(m.get("mutualRatio"))),
                            TuiTheme.fg(TuiTheme.Role.MUTED));
                    }
                    TuiTerminal.println(terminal, b2.toAnsi());
                } else {
                    TuiTerminal.println(terminal, new AttributedStringBuilder()
                        .append(String.format("  %2d ", i++) + name + " " + channel,
                            TuiTheme.fg(TuiTheme.Role.TEXT)).toAnsi());
                    TuiTerminal.println(terminal, new AttributedStringBuilder()
                        .append("     " + String.format("%.2f", amt) + " 亿",
                            TuiTheme.fg(TuiTheme.Role.TEXT))
                        .append(String.format("  %+.2f%%", ch),
                            TuiTheme.fg(ch >= 0 ? TuiTheme.Role.SUCCESS : TuiTheme.Role.ERROR)).toAnsi());
                    int barWidth = Math.max(4, Math.min(12, W - 18));
                    var b3 = new AttributedStringBuilder();
                    int len = max <= 0 ? 0 : (int) Math.round(amt / max * barWidth);
                    b3.append("     " + "█".repeat(Math.max(amt > 0 ? 1 : 0, len)),
                        TuiTheme.fg(TuiTheme.Role.PRIMARY));
                    if (m.get("mutualRatio") != null) {
                        b3.append(String.format("  占比 %.1f%%", TuiJson.dbl(m.get("mutualRatio"))),
                            TuiTheme.fg(TuiTheme.Role.MUTED));
                    }
                    TuiTerminal.println(terminal, b3.toAnsi());
                }
            }
        }
    }
}
