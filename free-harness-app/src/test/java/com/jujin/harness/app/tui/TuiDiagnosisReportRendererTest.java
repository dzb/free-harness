package com.jujin.harness.app.tui;

import org.jline.terminal.Terminal;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 诊断报告的结构化渲染：无 Markdown 也能着色，长报告详情由 detail 控制。 */
class TuiDiagnosisReportRendererTest {

    private static String strip(String s) {
        // Windows 终端输出 CRLF；断言按 LF 写，统一归一化后再比对。
        return s.replaceAll("\u001b\\[[0-9;]*m", "").replace("\r\n", "\n");
    }

    private static Map<String, Object> report() {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", "300750");
        m.put("name", "宁德时代");
        m.put("date", "2026-12-25");
        m.put("viewLabel", "完整诊断");
        m.put("investStyle", "value");
        m.put("decision", "UNDERWEIGHT");
        m.put("confidence", 62);
        m.put("position", 0);
        m.put("keyFactor", "安全边际不可核验");
        m.put("reasoning", "【核心依据】纯 FCF 口径价值≈210元≈现价。\n\n【证据一：安全边际不成立】跨锚折价不足10%。");
        m.put("invalidation", "价格跌破 165 元");
        m.put("confidenceBasis", "三项硬数据中仅一项已核验");
        m.put("detail", false);
        m.put("hint", "如需查看详细报告，输入「300750诊断结果」查看");
        // detail=false 时这些即使携带，也不应显示在短报告里
        m.put("investmentPlan", "投资计划正文");
        m.put("tradingPlan", "交易方案正文");
        m.put("riskDebateSummary", "风险辩论正文");
        m.put("debateSummary", "多轮辩论正文");
        m.put("assumptions", "[{\"assumption\":\"毛利率守住22%\",\"impactIfWrong\":\"critical\"}]");
        m.put("analystReports", "[{\"role\":\"analyst_technical\",\"summary\":\"技术摘要\","
            + "\"sentiment\":\"neutral\",\"confidence\":70}]");
        return m;
    }

    private static String render(Map<String, Object> report, boolean detail) throws Exception {
        var out = new ByteArrayOutputStream();
        try (Terminal term = new org.jline.terminal.impl.DumbTerminal(
                "test", "dumb", new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8)) {
            TuiDiagnosisReportRenderer.render(term, report, detail);
            term.writer().flush();
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void structuredReportIsColoredWithoutMarkdown() throws Exception {
        String raw = render(report(), false);
        String text = strip(raw);

        assertTrue(text.contains("━━ 诊断结论"));
        assertTrue(text.contains("宁德时代") && text.contains("300750"));
        assertTrue(text.contains("UNDERWEIGHT"));
        assertTrue(text.contains("62%") && text.contains("0%"));
        assertTrue(text.contains("▌关键因子"), text);
        assertTrue(text.contains("▌核心依据"), "【】必须被识别为章节标题: " + text);
        assertTrue(text.contains("▌证据一：安全边际不成立"), text);
        assertTrue(text.contains("▌失效条件（可证伪）"), text);
        assertTrue(text.contains("▌置信度依据"), text);
        assertTrue(text.contains("安全边际不可核验"), text);
        assertEquals(TuiTheme.Role.WARNING, TuiDiagnosisReportRenderer.decisionColor("UNDERWEIGHT"),
            "UNDERWEIGHT 应用谨慎语义色，不再一律绿色");
        assertEquals(TuiTheme.Role.INFO, TuiDiagnosisReportRenderer.decisionColor("HOLD"));
        assertEquals(TuiTheme.Role.SUCCESS, TuiDiagnosisReportRenderer.decisionColor("BUY"));
    }

    @Test
    void degradedReportShowsWarning() throws Exception {
        var m = report();
        m.put("degraded", true);
        m.put("failedNodes", java.util.List.of("pm_loop:missing_invalidation", "pm_loop:missing_plan"));
        String text = strip(render(m, false));
        assertTrue(text.contains("⚠ 结果不完整"), text);
        assertTrue(text.contains("pm_loop:missing_invalidation"), text);
        assertTrue(text.contains("结论强度受限"), text);
    }

    @Test
    void chatTextWithReportUsesStructuredRenderer() throws Exception {
        var out = new ByteArrayOutputStream();
        try (Terminal term = new org.jline.terminal.impl.DumbTerminal(
                "test", "dumb", new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8)) {
            var view = new TuiChatView(new TuiApiClient("http://127.0.0.1:1"), new TuiSessionState(),
                (data, t, streamed) -> { });
            view.renderChat(Map.of("type", "TEXT", "text", "旧纯文本", "report", report()), term, false);
            term.writer().flush();
        }
        String text = strip(out.toString(StandardCharsets.UTF_8));
        assertTrue(text.contains("━━ 诊断结论"), text);
        assertTrue(text.contains("▌核心依据"), text);
        assertFalse(text.contains("旧纯文本"), "report 存在时不再重复渲染旧 text");
    }

    @Test
    void shortReportDoesNotDumpDetailSections() throws Exception {
        String text = strip(render(report(), false));
        assertFalse(text.contains("投资计划正文"), text);
        assertFalse(text.contains("风险辩论正文"), text);
        assertFalse(text.contains("分析师报告"), text);
    }

    @Test
    void detailAddsPlansDebateAssumptionsAndAnalystReports() throws Exception {
        String text = strip(render(report(), true));
        assertTrue(text.contains("▌投资计划") && text.contains("投资计划正文"), text);
        assertTrue(text.contains("▌交易方案") && text.contains("交易方案正文"), text);
        assertTrue(text.contains("▌风险辩论") && text.contains("风险辩论正文"), text);
        assertTrue(text.contains("▌多轮辩论") && text.contains("多轮辩论正文"), text);
        assertTrue(text.contains("▌关键假设") && text.contains("毛利率守住22%"), text);
        assertTrue(text.contains("▌分析师报告") && text.contains("技术面") && text.contains("技术摘要"), text);
    }

    @Test
    void inlineOrdinalsSplitIntoParagraphsWithBlankLines() throws Exception {
        var m = report();
        m.put("detail", true);
        m.put("debateSummary",
            "观察员核心矛盾：价格结构关键但持仓跑输。(1) 量价背离已持续 12 日，累计换手 18.6%；"
            + "(2) 北向连续 5 日净流出。(3) 融资余额回落至 238 亿。①风险收益比劣化。②缺口未回补。");
        String text = strip(render(m, true));
        // 序号前断段：每个序号各自成段，段间有空行
        assertTrue(text.contains("(1) 量价背离"), text);
        assertTrue(text.contains("(2) 北向"), text);
        assertTrue(text.contains("(3) 融资余额"), text);
        assertTrue(text.contains("①风险收益比"), text);
        assertTrue(text.contains("②缺口未回补"), text);
        assertTrue(text.contains("\n\n") && text.indexOf("(1)") < text.indexOf("(2)"), text);
        // 序号段之间确有空行相隔
        int i1 = text.indexOf("(1) 量价背离");
        int i2 = text.indexOf("(2) 北向");
        assertTrue(text.substring(i1, i2).contains("\n\n"), "序号段之间应有空行: " + text);
    }

    @Test
    void consecutiveOrdinalsAreReferencesNotBreaks() throws Exception {
        var m = report();
        m.put("detail", true);
        m.put("debateSummary",
            "(5) 宁德自身装车份额对中创新航8.9%。在(1)(2)未落地前，仓位系数不应超过50%。①②均已述。");
        String text = strip(render(m, true));
        // (1)(2) 是引用：不得被切成孤段，也不得在引用处断段
        assertTrue(text.contains("在(1)(2)未落地前"), text);
        assertFalse(text.contains("\n\n(2)"), "引用序号前不应断段: " + text);
        assertTrue(text.contains("①②均已述"), text);
    }

    @Test
    void decimalsAndDatesAreNotSplitAsOrdinals() throws Exception {
        var m = report();
        m.put("detail", true);
        m.put("debateSummary", "PE(静) 22.45，PB 2.10，2026.11 营收增长 18.6%。");
        String text = strip(render(m, true));
        assertTrue(text.contains("22.45") && text.contains("2.10") && text.contains("2026.11"), text);
        assertFalse(text.contains("\n  ("), "小数不应被当成序号断段: " + text);
    }
}
