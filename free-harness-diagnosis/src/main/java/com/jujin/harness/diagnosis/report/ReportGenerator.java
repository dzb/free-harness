package com.jujin.harness.diagnosis.report;
import com.jujin.harness.diagnosis.DiagnosisResult.AnalystReport;
import com.jujin.harness.diagnosis.DiagnosisResult.Decision;

import com.jujin.harness.diagnosis.analyst.AnalystFundamentals;
import com.jujin.harness.diagnosis.analyst.AnalystHotMoney;
import com.jujin.harness.diagnosis.analyst.AnalystLockup;
import com.jujin.harness.diagnosis.analyst.AnalystTechnical;
import com.jujin.harness.diagnosis.analyst.AnalystNews;
import com.jujin.harness.diagnosis.analyst.AnalystPolicy;
import com.jujin.harness.diagnosis.analyst.AnalystSentiment;
import com.jujin.harness.diagnosis.DiagnosisResult;


/**
 * Generates a self-contained HTML report from a DiagnosisResult.
 * Can be opened in browser, printed, or saved as PDF.
 */
public final class ReportGenerator {

    private ReportGenerator() {}

    public static String toHtml(DiagnosisResult r) {
        return """
        <!DOCTYPE html><html lang="zh"><head><meta charset="UTF-8">
        <title>%s (%s) 诊股报告</title>
        <style>
          body{font-family:'Segoe UI',system-ui,sans-serif;max-width:900px;margin:0 auto;padding:20px;color:#1a1a1a}
          h1{font-size:24px;margin:0 0 4px} h2{font-size:16px;border-bottom:2px solid #e0e0e0;padding-bottom:4px;margin:24px 0 12px}
          .meta{color:#666;font-size:13px;margin-bottom:20px}
          .decision{display:inline-block;padding:8px 24px;border-radius:8px;font-size:22px;font-weight:700;margin-right:16px}
          .BUY{background:#ffe0e0;color:#d32f2f}.OVERWEIGHT{background:#fff3e0;color:#f57c00}
          .HOLD{background:#e0e0e0;color:#666}.UNDERWEIGHT{background:#e8f5e9;color:#388e3c}
          .SELL{background:#e0f2f1;color:#00796b}
          .conf{font-size:14px;color:#888}.reason{line-height:1.8;margin:12px 0}
          .analyst{border-left:3px solid #e0e0e0;padding:6px 12px;margin:8px 0}
          .analyst .role{font-weight:600;font-size:13px}.analyst .summary{color:#555;font-size:13px}
          pre{white-space:pre-wrap;font-size:12px;line-height:1.6;background:#f5f5f5;padding:12px;border-radius:6px}
          .detail{margin:10px 0;border-left:3px solid #b0b0b0;padding:4px 12px}
          .drow{display:flex;gap:8px;font-size:13px;line-height:1.7}
          .dlabel{flex:0 0 84px;color:#666;font-weight:600}
          .dvalue{color:#1a1a1a}
          @media print{body{font-size:11px} pre{background:#fff;border:1px solid #ccc}}
        </style></head><body>
        <h1>%s (%s) 诊股报告</h1>
        <div class="meta">日期: %s | 市场: CN</div>
        <div class="decision %s">%s</div>
        <span class="conf">置信度: %s%% | 仓位: %s%%</span>
        <h2>投资决策</h2>
        %s
        <p class="reason">%s</p>
        %s
        %s
        %s
        %s
        <h2>因子证据包（宿主计算）</h2>%s
        <h2>分析师报告</h2>%s
        </body></html>
        """.formatted(
            esc(r.tickerName()), esc(r.ticker()), esc(r.tickerName()), esc(r.ticker()),
            esc(r.date()), r.decision().name(), label(r.decision()),
            r.confidence(), r.position(), decisionDetailHtml(r), esc(r.reasoning()),
            section("投资计划", r.investmentPlan()),
            section("交易方案", r.tradingPlan()),
            section("风险辩论", r.riskDebateSummary()),
            section("多轮辩论", r.debateSummary()),
            evidenceHtml(r), analystsHtml(r)
        );
    }

    private static String evidenceHtml(DiagnosisResult r) {
        var e = r.evidencePack();
        if (e == null) return "";
        var sb = new StringBuilder("<div class=\"detail\"><pre>");
        sb.append(esc(e.promptText())).append("</pre></div>");
        return sb.toString();
    }

    /** Key factor / dissent ruling / invalidation / confidence basis — the auditable core. */
    private static String decisionDetailHtml(DiagnosisResult r) {
        var sb = new StringBuilder("<div class=\"detail\">");
        boolean any = false;
        any |= row(sb, "核心依据", r.keyFactor());
        any |= row(sb, "分歧裁决", r.dissentRuling());
        any |= row(sb, "失效条件", r.invalidation());
        any |= row(sb, "置信度依据", r.confidenceBasis());
        return any ? sb.append("</div>").toString() : "";
    }

    private static boolean row(StringBuilder sb, String label, String value) {
        if (value == null || value.isBlank()) return false;
        sb.append("<div class=\"drow\"><span class=\"dlabel\">")
          .append(esc(label)).append("</span><span class=\"dvalue\">")
          .append(esc(value)).append("</span></div>");
        return true;
    }

    private static String section(String title, String content) {
        if (content == null || content.isBlank()) return "";
        return "<h2>" + esc(title) + "</h2><pre>" + esc(content) + "</pre>";
    }

    private static String analystsHtml(DiagnosisResult r) {
        StringBuilder sb = new StringBuilder();
        for (AnalystReport a : r.analystReports()) {
            sb.append("<div class=\"analyst\"><span class=\"role\">")
              .append(esc(roleLabel(a.role()))).append("</span> ")
              .append(sentimentEmoji(a.sentiment()))
              .append("<div class=\"summary\">").append(esc(a.summary())).append("</div></div>");
        }
        return sb.toString();
    }

    private static String label(Decision d) { return switch (d) {
        case BUY -> "买入"; case OVERWEIGHT -> "增持"; case HOLD -> "持有";
        case UNDERWEIGHT -> "减持"; case SELL -> "卖出"; }; }

    private static String roleLabel(String r) { return switch (r) {
        case AnalystTechnical.ROLE       -> "技术面";
        case AnalystFundamentals.ROLE -> "基本面";
        case AnalystSentiment.ROLE    -> "市场情绪";
        case AnalystNews.ROLE         -> "财经新闻";
        case AnalystPolicy.ROLE       -> "政策分析";
        case AnalystLockup.ROLE       -> "解禁监控";
        case AnalystHotMoney.ROLE     -> "游资追踪";
        default -> r; }; }

    private static String sentimentEmoji(String s) {
        return "bullish".equals(s) ? "🟢" : "bearish".equals(s) ? "🔴" : "🟡";
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&","&amp;").replace("<","&lt;")
            .replace(">","&gt;").replace("\"","&quot;");
    }
}
