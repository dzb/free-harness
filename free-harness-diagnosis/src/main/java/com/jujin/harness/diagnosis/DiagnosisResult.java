package com.jujin.harness.diagnosis;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.diagnosis.report.ReportGenerator;
import com.jujin.harness.diagnosis.role.RoleCatalog;

import com.jujin.harness.market.StockInfo;

import java.math.BigDecimal;
import java.util.List;

/** Structured output from the diagnosis pipeline. */
public record DiagnosisResult(
    String ticker,
    String tickerName,
    String date,
    Decision decision,
    BigDecimal confidence,
    String reasoning,
    List<AnalystReport> analystReports,
    String debateSummary,
    // ── Phase 2: Investment plan + Trader ──────────────
    String investmentPlan,
    String tradingPlan,
    // ── Phase 3: Risk debate ──────────────────────────
    String riskDebateSummary,
    // ── Phase 4: Position sizing ──────────────────────
    BigDecimal position,        // 0-100, percentage of portfolio
    // ── StockInfo metadata ────────────────────────────
    StockInfo stockInfo,        // 股票分类元数据（交易所/板块/行业/概念），可选
    // ── PM decision detail (auditability of the final call) ──
    String keyFactor,           // 决定判断的唯一最关键因素
    String dissentRuling,       // 对中立裁判指出分歧的裁决
    String invalidation,        // 何种可观测情况出现则本判断失效
    String confidenceBasis,     // 置信度锚点说明
    /** 本判断依赖的关键假设（2026-11-16：DAG 的 assumptions 节点产物 / PM loop 输出）。 */
    String assumptions,
    /**
     * 执行策略标识：{@code dag}（固定图，可复现）/ {@code pm-loop}（PM 编排，对话路径）。
     * 2026-11-16 补齐——此前文档声称有此字段但实现里没有。
     */
    String orchestration,
    // ── run 健康状态（审计 3.2）：软降级节点清单与整体退化标记 ──
    List<String> failedNodes,   // 本次 run 中失败(非裁剪跳过)的节点名
    boolean degraded,           // failedNodes 非空
    /**
     * 本轮诊断的确定性证据包（分数/因子贡献/覆盖率/快照）。可为 null（旧记录、
     * 回测直调路径或证据计算失败）；不参与决策正确性，只负责可审计的解释依据。
     */
    AnalysisEvidencePack evidencePack
) {
    public DiagnosisResult {
        if (position == null) position = BigDecimal.ZERO;
        if (confidence == null) confidence = BigDecimal.ZERO;
        if (failedNodes == null) failedNodes = List.of();
        if (assumptions == null) assumptions = "";
        if (orchestration == null) orchestration = "dag";
        degraded = !failedNodes.isEmpty();
    }

    /** 整跑失败标记 — 只能由 fallback/致命错误写入，不得当作可用结论缓存。 */
    public static final String FAILED_NODE_PM_LOOP = "pm_loop:failed";

    /**
     * 整跑是否失败（不是"部分节点降级"）。失败结果仍可落账供审计，但不得
     * 被当日缓存命中、不得冒充"今日已完成"。
     */
    public boolean isFailed() {
        return failedNodes.contains(FAILED_NODE_PM_LOOP);
    }


    /** 给既有结果附加/替换证据包（其他字段保持原样）。 */
    public DiagnosisResult withEvidencePack(AnalysisEvidencePack pack) {
        return new DiagnosisResult(ticker, tickerName, date, decision, confidence, reasoning,
            analystReports, debateSummary, investmentPlan, tradingPlan, riskDebateSummary,
            position, stockInfo, keyFactor, dissentRuling, invalidation, confidenceBasis,
            assumptions, orchestration, failedNodes, degraded, pack);
    }

    /** 兼容旧 21 参构造（无 evidencePack）——默认 null。 */
    public DiagnosisResult(String ticker, String tickerName, String date, Decision decision,
            BigDecimal confidence, String reasoning, List<AnalystReport> analystReports,
            String debateSummary, String investmentPlan, String tradingPlan, String riskDebateSummary,
            BigDecimal position, StockInfo stockInfo, String keyFactor, String dissentRuling,
            String invalidation, String confidenceBasis, String assumptions,
            String orchestration, List<String> failedNodes, boolean degraded) {
        this(ticker, tickerName, date, decision, confidence, reasoning, analystReports,
            debateSummary, investmentPlan, tradingPlan, riskDebateSummary, position, stockInfo,
            keyFactor, dissentRuling, invalidation, confidenceBasis, assumptions, orchestration,
            failedNodes, degraded, null);
    }

    /** 兼容 19 参构造（无 orchestration）——默认 dag。 */
    public DiagnosisResult(String ticker, String tickerName, String date, Decision decision,
            BigDecimal confidence, String reasoning, List<AnalystReport> analystReports,
            String debateSummary, String investmentPlan, String tradingPlan, String riskDebateSummary,
            BigDecimal position, StockInfo stockInfo, String keyFactor, String dissentRuling,
            String invalidation, String confidenceBasis, String assumptions,
            List<String> failedNodes, boolean degraded) {
        this(ticker, tickerName, date, decision, confidence, reasoning, analystReports,
            debateSummary, investmentPlan, tradingPlan, riskDebateSummary, position, stockInfo,
            keyFactor, dissentRuling, invalidation, confidenceBasis, assumptions,
            "dag", failedNodes, degraded);
    }

    /**
     * 兼容旧 18 参构造（无 assumptions 字段）——2026-11-16 加 assumptions 时
     * 保留此重载，避免全部既有调用点/测试改写。
     */
    public DiagnosisResult(String ticker, String tickerName, String date, Decision decision,
            BigDecimal confidence, String reasoning, List<AnalystReport> analystReports,
            String debateSummary, String investmentPlan, String tradingPlan, String riskDebateSummary,
            BigDecimal position, StockInfo stockInfo, String keyFactor, String dissentRuling,
            String invalidation, String confidenceBasis, List<String> failedNodes, boolean degraded) {
        this(ticker, tickerName, date, decision, confidence, reasoning, analystReports,
            debateSummary, investmentPlan, tradingPlan, riskDebateSummary, position, stockInfo,
            keyFactor, dissentRuling, invalidation, confidenceBasis, "", "dag", failedNodes, degraded);
    }

    /** 兼容旧构造（无健康状态字段）的工厂。 */
    public DiagnosisResult(String ticker, String tickerName, String date, Decision decision,
            BigDecimal confidence, String reasoning, List<AnalystReport> analystReports,
            String debateSummary, String investmentPlan, String tradingPlan, String riskDebateSummary,
            BigDecimal position, StockInfo stockInfo, String keyFactor, String dissentRuling,
            String invalidation, String confidenceBasis) {
        this(ticker, tickerName, date, decision, confidence, reasoning, analystReports,
            debateSummary, investmentPlan, tradingPlan, riskDebateSummary, position, stockInfo,
            keyFactor, dissentRuling, invalidation, confidenceBasis, "", "dag", List.of(), false);
    }

    /** 5-tier rating matching TradingAgents-astock's PortfolioRating. */
    public enum Decision {
        BUY,
        OVERWEIGHT,
        HOLD,
        UNDERWEIGHT,
        SELL,

        /** 归一 LLM 决策档位输出；无法识别 → null（调用方计入降级，不静默吞成 HOLD）。 */
        ;
        public static Decision fromLlm(String raw) {
            if (raw == null) return null;
            String s = raw.trim().toUpperCase(java.util.Locale.ROOT);
            if (s.contains("OVERWEIGHT") || s.contains("增持") || s.contains("超配")) return OVERWEIGHT;
            if (s.contains("UNDERWEIGHT") || s.contains("减持") || s.contains("低配")) return UNDERWEIGHT;
            if (s.contains("STRONGBUY") || s.equals("BUY") || s.contains("买入")
                    || s.contains("强烈推荐")) return BUY;
            if (s.contains("SELL") || s.contains("卖出") || s.contains("清仓")
                    || s.contains("回避") || s.contains("AVOID")) return SELL;
            if (s.equals("HOLD") || s.contains("持有") || s.contains("观望")
                    || s.contains("中性")) return HOLD;
            return null;
        }
    }

    public record AnalystReport(
        String role,
        String summary,
        String sentiment,
        int confidence
    ) {
        /**
         * 历史兼容归一（2026-11-17 设计）：账本/memory 反序列化的旧记录 role 可能是
         * 三代旧形态（role_market / market / analyst-market）——构造即归一到新 id，
         * 下游（ReportGenerator/记忆注入/pm prompt）无需各自处理。
         */
        public AnalystReport {
            role = com.jujin.harness.diagnosis.role.RoleCatalog.normalizeLegacy(role);
        }
    }
}
