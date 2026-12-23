package com.jujin.harness.app.diagnosis.handler;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.app.diagnosis.DiagnosisRunService;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.report.DiagnosisReportV2;
import com.jujin.harness.diagnosis.report.ReportGenerator;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;


/**
 * Report rendering route.
 *
 * <p><b>默认只渲染存量诊断</b>（2026-11-21）：此前本接口每次点击都 {@code graph.diagnose(...)}
 * 重跑一整轮 DAG（LLM 调用 1–2 分钟 + 一次费用）——用户刚看完诊断，点"导出报告"等于再诊一次。
 * 现在默认取该股最近一条**正式**（FORMAL）诊断记录渲染；只有显式 {@code ?refresh=1}
 * 才走重跑路径（旧行为，外部脚本可能依赖）。默认路径也不要求 LLM 可用（只读存量）。
 */
public final class ReportHandlers {

    private ReportHandlers() {}

    public static final class Report implements RouteHandler {
        private final DiagnosisRunService runs;
        private final LlmReadiness llm;
        private final JsonlDiagnosisStore store;

        public Report(@Inject DiagnosisRunService runs, @Inject LlmReadiness llm,
                      @Inject JsonlDiagnosisStore store) {
            this.llm = llm;
            this.runs = runs;
            this.store = store;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code");
            if (refreshRequested(queryParam(ctx, "refresh"))) {
                // 旧行为：现场重跑（需要 LLM）
                if (!HandlerSupport.requireLlm(ctx, llm)) return;
                var outcome = runs.runFresh(new DiagnosisRunService.Request(
                    Market.CN, code, InvestStyleProfile.of(runs.defaultStyleId()), "full",
                    null, null, null, false));
                var refreshed = outcome.result();
                if (refreshed == null) {
                    ctx.sendJson(500, Map.of("error", "诊断未返回结果"));
                    return;
                }
                ctx.sendJson(200, Map.of("html", ReportGenerator.toHtml(refreshed)));
                return;
            }
            var recent = store.loadRecent(code, Market.CN, 1);
            if (recent.isEmpty()) {
                ctx.sendJson(404, Map.of("error",
                    "该股还没有正式诊断记录，请先诊股，或加 ?refresh=1 现场重跑"));
                return;
            }
            var result = fromRecord(recent.get(0));
            if ("json".equalsIgnoreCase(queryParam(ctx, "format"))
                    || "v2".equalsIgnoreCase(queryParam(ctx, "format"))) {
                ctx.sendJson(200, DiagnosisReportV2.of(result).toJson());
                return;
            }
            ctx.sendJson(200, Map.of("html", ReportGenerator.toHtml(result)));
        }
    }

    /** {@code refresh=1/true/yes} 才重跑；其余（含缺省）走存量。 */
    static boolean refreshRequested(String raw) {
        if (raw == null) return false;
        String v = raw.strip().toLowerCase(Locale.ROOT);
        return v.equals("1") || v.equals("true") || v.equals("yes") || v.equals("on");
    }

    /**
     * 存量诊断记录 → {@link DiagnosisResult}（纯函数，脏记录一律兜底、绝不抛）。
     *
     * <p>记录形状见 {@code JsonlDiagnosisStore.parseEntry}：{@code confidence/position}
     * 是 Integer，其余字段是 String（缺失即不带该键）。{@code decision} 无法识别时退
     * {@code HOLD} 并把原文前置于 reasoning——不能让一条脏记录把整份报告变成 500。
     */
    static DiagnosisResult fromRecord(Map<String, Object> r) {
        if (r == null) r = Map.of();
        String rawDecision = str(r.get("decision")).strip();
        var decision = DiagnosisResult.Decision.HOLD;
        String reasoning = str(r.get("reasoning"));
        if (!rawDecision.isEmpty()) {
            try {
                decision = DiagnosisResult.Decision.valueOf(rawDecision.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                reasoning = "[原始决策: " + rawDecision + "] " + reasoning;
            }
        }
        var failedNodes = new java.util.ArrayList<String>();
        for (String node : str(r.get("failedNodes")).split(",")) {
            if (!node.isBlank()) failedNodes.add(node.strip());
        }
        String orchestration = str(r.get("orchestration")).strip();
        if (orchestration.isEmpty()) orchestration = "dag";
        DiagnosisResult result = new DiagnosisResult(
            str(r.get("code")),
            str(r.get("name")),
            str(r.get("date")),
            decision,
            decimal(r.get("confidence")),
            reasoning,
            List.of(),
            str(r.get("debateSummary")),
            str(r.get("investmentPlan")),
            str(r.get("tradingPlan")),
            str(r.get("riskDebateSummary")),
            decimal(r.get("position")),
            null,
            str(r.get("keyFactor")),
            str(r.get("dissentRuling")),
            str(r.get("invalidation")),
            str(r.get("confidenceBasis")),
            str(r.get("assumptions")),
            orchestration,
            failedNodes,
            bool(r.get("degraded")));
        var evidence = AnalysisEvidencePack.fromJsonString(str(r.get("evidencePack")));
        return evidence == null ? result : result.withEvidencePack(evidence);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** 数值兜底：Number 直取，字符串解析，缺失/非法 → 0（不抛）。 */
    private static BigDecimal decimal(Object o) {
        if (o instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        String s = str(o).strip();
        if (s.isEmpty()) return BigDecimal.ZERO;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private static boolean bool(Object o) {
        if (o instanceof Boolean b) return b;
        String s = str(o).strip().toLowerCase(Locale.ROOT);
        return s.equals("true") || s.equals("1") || s.equals("yes") || s.equals("on");
    }
}
