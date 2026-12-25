package com.jujin.harness.app.tui;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

/**
 * 诊断结果的结构化 TUI 渲染。
 *
 * <p>诊断文本通常来自固定的 {@code DiagnosisSummaryFormatter} 或 LLM 的【…】分节，
 * 不包含 Markdown 的 # / **，因此不能依赖 {@link TuiMarkdownRenderer#md(String)}
 * 才有颜色。本渲染器直接读结构化字段决定层级与语义色；正文仍保留原文，不重写数字。
 */
final class TuiDiagnosisReportRenderer {

    private static final Pattern BRACKET_SECTION = Pattern.compile("【[^】\\n]{1,32}】");

    private TuiDiagnosisReportRenderer() { }

    static void render(Terminal t, Map<String, Object> report) {
        boolean detail = truthy(report.get("detail"));
        render(t, report, detail);
    }

    static void render(Terminal t, Map<String, Object> report, boolean detail) {
        if (report == null || report.isEmpty()) return;
        String code = first(report, "code", "ticker");
        String name = first(report, "name", "tickerName");
        String date = first(report, "date");
        String view = first(report, "viewLabel", "view");
        String style = first(report, "investStyle", "style");
        String decision = first(report, "decision");
        String confidence = percent(first(report, "confidence"));
        String position = percent(first(report, "position"));

        conclusionTitle(t, code, name, date, view, style);
        metrics(t, decision, confidence, position);
        if (truthy(report.get("degraded"))) {
            String failed = failedSummary(report.get("failedNodes"));
            var wb = new AttributedStringBuilder();
            wb.append("  ⚠ 结果不完整", TuiTheme.bold(TuiTheme.Role.WARNING));
            if (!failed.isBlank()) wb.append(" · " + failed, TuiTheme.fg(TuiTheme.Role.WARNING));
            wb.append(" · 结论强度受限", TuiTheme.fg(TuiTheme.Role.MUTED));
            TuiTerminal.println(t, wb.toAnsi());
        }

        section(t, "关键因子", first(report, "keyFactor"), TuiTheme.Role.HEADING);

        String reasoning = first(report, "reasoning");
        if (!reasoning.isBlank()) {
            if (BRACKET_SECTION.matcher(reasoning).find()) narrative(t, reasoning);
            else section(t, "诊断摘要", reasoning, TuiTheme.Role.HEADING);
        }

        section(t, "失效条件（可证伪）", first(report, "invalidation"), TuiTheme.Role.WARNING);
        section(t, "置信度依据", first(report, "confidenceBasis"), TuiTheme.Role.HEADING);

        if (detail) {
            section(t, "投资计划", first(report, "investmentPlan"), TuiTheme.Role.HEADING);
            section(t, "交易方案", first(report, "tradingPlan"), TuiTheme.Role.HEADING);
            section(t, "风险辩论", first(report, "riskDebateSummary"), TuiTheme.Role.HEADING);
            section(t, "多轮辩论", first(report, "debateSummary"), TuiTheme.Role.HEADING);
            section(t, "异议裁决", first(report, "dissentRuling"), TuiTheme.Role.HEADING);
            assumptions(t, first(report, "assumptions"));
            analysts(t, first(report, "analystReports", "analystReportsJson"));
        }

        String hint = first(report, "hint");
        if (!hint.isBlank()) {
            var hb = new AttributedStringBuilder();
            if (truthy(report.get("degraded")) || hint.contains("⚠")) {
                hb.append("  ⚠ " + hint.replace('\n', ' '), TuiTheme.fg(TuiTheme.Role.WARNING));
            } else {
                hb.append("  " + hint, TuiTheme.fg(TuiTheme.Role.MUTED));
            }
            TuiTerminal.println(t, hb.toAnsi());
        }
    }

    private static void conclusionTitle(Terminal t, String code, String name, String date,
                                        String view, String style) {
        int width = Math.max(30, TuiMarkdownRenderer.terminalWidth(t) - 4);
        String title = "  ━━ 诊断结论 ";
        int gap = Math.max(4, width - TuiMarkdownRenderer.displayWidth(title));
        var hb = new AttributedStringBuilder();
        hb.append(title, TuiTheme.bold(TuiTheme.Role.HEADING));
        hb.append("━".repeat(gap), TuiTheme.fg(TuiTheme.Role.BORDER));
        TuiTerminal.println(t, hb.toAnsi());

        var mb = new AttributedStringBuilder();
        mb.append("  ");
        if (!name.isBlank()) mb.append(name, TuiTheme.bold(TuiTheme.Role.STRONG));
        if (!code.isBlank()) {
            if (!name.isBlank()) mb.append("  ");
            mb.append(code, TuiTheme.fg(TuiTheme.Role.CODE));
        }
        if (!date.isBlank()) mb.append("  ·  " + date, TuiTheme.fg(TuiTheme.Role.MUTED));
        if (!view.isBlank()) mb.append("  ·  " + view, TuiTheme.fg(TuiTheme.Role.INFO));
        if (!style.isBlank()) mb.append("  ·  " + style, TuiTheme.fg(TuiTheme.Role.MUTED));
        TuiTerminal.println(t, mb.toAnsi());
    }

    private static void metrics(Terminal t, String decision, String confidence, String position) {
        var b = new AttributedStringBuilder();
        b.append("  决策  ", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(decision.isBlank() ? "—" : decision, TuiTheme.bold(decisionColor(decision)));
        b.append("     置信度  ", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(confidence.isBlank() ? "—" : confidence, TuiTheme.fg(TuiTheme.Role.TEXT));
        b.append("     建议仓位  ", TuiTheme.fg(TuiTheme.Role.MUTED));
        b.append(position.isBlank() ? "—" : position, TuiTheme.fg(TuiTheme.Role.TEXT));
        TuiTerminal.println(t, b.toAnsi());
    }

    static TuiTheme.Role decisionColor(String decision) {
        String d = decision == null ? "" : decision.strip().toUpperCase(java.util.Locale.ROOT);
        if (d.equals("BUY") || d.equals("OVERWEIGHT") || d.contains("买入") || d.contains("增持"))
            return TuiTheme.Role.SUCCESS;
        if (d.equals("UNDERWEIGHT") || d.equals("SELL") || d.contains("减持") || d.contains("卖出"))
            return TuiTheme.Role.WARNING;
        return TuiTheme.Role.INFO;
    }

    /** 输出一个「▌标题」+ 原文段落；正文不改变数字或措辞。 */
    private static void section(Terminal t, String title, String text, TuiTheme.Role color) {
        if (text == null || text.isBlank()) return;
        TuiTerminal.println(t, "");
        var hb = new AttributedStringBuilder();
        hb.append("  ▌", TuiTheme.bold(color));
        hb.append(title, TuiTheme.bold(color));
        TuiTerminal.println(t, hb.toAnsi());
        body(t, text);
    }

    /**
     * 把 reasoning 内的【核心依据】/【已核验证据】等平文本子标题转成有层级的块。
     * 这是报告最常见的输入形态；不依赖 LLM 记得写 Markdown。
     */
    private static void narrative(Terminal t, String text) {
        Matcher m = BRACKET_SECTION.matcher(text);
        int pos = 0;
        boolean first = true;
        while (m.find()) {
            if (m.start() > pos) {
                body(t, text.substring(pos, m.start()));
                first = false;
            }
            if (!first) TuiTerminal.println(t, "");
            String label = m.group().substring(1, m.group().length() - 1);
            TuiTerminal.println(t, new AttributedStringBuilder()
                .append("  ▌", TuiTheme.bold(TuiTheme.Role.HEADING))
                .append(label, TuiTheme.bold(TuiTheme.Role.HEADING)).toAnsi());
            pos = m.end();
            first = false;
        }
        if (pos < text.length()) body(t, text.substring(pos));
    }

    private static void body(Terminal t, String text) {
        if (text == null || text.isBlank()) return;
        int width = Math.max(20, TuiMarkdownRenderer.terminalWidth(t) - 4);
        boolean previousBlank = false;
        for (String raw : text.split("\\R", -1)) {
            if (raw.isBlank()) {
                if (!previousBlank) TuiTerminal.println(t, "");
                previousBlank = true;
                continue;
            }
            previousBlank = false;
            boolean heading = raw.strip().matches("^#{1,4}\\s+.*");
            for (String part : TuiMarkdownRenderer.wrapStyledMarkdown(raw.strip(), width, heading))
                TuiTerminal.println(t, "  " + part);
        }
    }

    /** assumptions 字段是 JSON 数组；提取最有用的假设文本，无法解析时不伪造。 */
    private static void assumptions(Terminal t, String raw) {
        if (raw == null || raw.isBlank()) return;
        try {
            var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(raw);
            if (arr == null || arr.size() == 0) return;
            TuiTerminal.println(t, "");
            TuiTerminal.println(t, new AttributedStringBuilder()
                .append("  ▌", TuiTheme.bold(TuiTheme.Role.HEADING))
                .append("关键假设", TuiTheme.bold(TuiTheme.Role.HEADING)).toAnsi());
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                String a = o.getString("assumption");
                if (a == null || a.isBlank()) continue;
                String impact = o.getString("impactIfWrong");
                body(t, "• " + a + (impact == null || impact.isBlank() ? "" : "  [" + impact + "]"));
            }
        } catch (Exception ignored) {
            // 非数组旧字段：正文里已有原始诊断摘要，不冒险把它当结构化数据显示。
        }
    }

    /** analystReports 是 [{role,summary,sentiment,confidence}] JSON；仅展开视图展示。 */
    private static void analysts(Terminal t, String raw) {
        if (raw == null || raw.isBlank()) return;
        try {
            var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(raw);
            if (arr == null || arr.size() == 0) return;
            TuiTerminal.println(t, "");
            TuiTerminal.println(t, new AttributedStringBuilder()
                .append("  ▌", TuiTheme.bold(TuiTheme.Role.HEADING))
                .append("分析师报告", TuiTheme.bold(TuiTheme.Role.HEADING)).toAnsi());
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                String role = roleLabel(o.getString("role"));
                String sentiment = o.getString("sentiment");
                String conf = percent(o.getString("confidence"));
                StringBuilder head = new StringBuilder("  ").append(role);
                if (sentiment != null && !sentiment.isBlank()) head.append(" · ").append(sentiment);
                if (conf != null && !conf.isBlank()) head.append(" · 置信 ").append(conf);
                TuiTerminal.println(t, new AttributedStringBuilder()
                    .append(head.toString(), TuiTheme.fg(TuiTheme.Role.ACCENT)).toAnsi());
                String summary = o.getString("summary");
                if (summary != null && !summary.isBlank()) narrative(t, summary);
            }
        } catch (Exception ignored) { }
    }

    private static String roleLabel(String role) {
        if (role == null) return "分析师";
        return switch (role) {
            case "analyst_technical" -> "技术面";
            case "analyst_fundamentals" -> "基本面";
            case "analyst_sentiment" -> "情绪面";
            case "analyst_news" -> "新闻面";
            case "analyst_policy" -> "政策面";
            case "analyst_lockup" -> "解禁面";
            case "analyst_hot_money" -> "游资面";
            default -> role;
        };
    }

    private static String failedSummary(Object failed) {
        if (failed == null) return "";
        if (failed instanceof java.util.Collection<?> c) {
            return String.join(", ", c.stream().map(String::valueOf).toList());
        }
        return String.valueOf(failed);
    }

    private static String first(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v != null && !String.valueOf(v).isBlank()) return String.valueOf(v);
        }
        return "";
    }

    private static boolean truthy(Object v) {
        return v instanceof Boolean b ? b : "true".equalsIgnoreCase(String.valueOf(v));
    }

    private static String percent(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.strip();
        boolean hadPercent = s.endsWith("%");
        if (hadPercent) s = s.substring(0, s.length() - 1).strip();
        try {
            double d = Double.parseDouble(s);
            if (!hadPercent && d > 0 && d <= 1.0) d *= 100;
            if (Math.abs(d - Math.rint(d)) < 0.0005) return Math.round(d) + "%";
            return String.format(java.util.Locale.ROOT, "%.1f%%", d);
        } catch (Exception e) {
            return raw;
        }
    }
}
