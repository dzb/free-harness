/**
 * Diagnosis stage ordering — the UI-side mirror of the DAG in
 * `graphs/stock-diagnosis.json`.
 *
 * The SSE `label` for each step is the DAG node's `title`, so these keys MUST
 * match those titles verbatim, and the numeric order MUST match the execution
 * order (which mirrors each node's `meta.progress`). Keep both statements true
 * when editing the graph — a mismatch silently relegates a stage to order 99.
 */
export const STAGE_ORDER: Record<string, number> = {
  '数据采集': 1,
  '技术面分析': 2, '基本面分析': 3, '情绪分析': 4, '新闻分析': 5, '政策分析': 6, '解禁分析': 7, '游资分析': 8,
  '数据质量门控': 9, '研报综合': 10, '关键假设评估': 11,
  '多方辩论 R1': 12, '空方辩论 R1': 13, '多方辩论 R2': 14, '空方辩论 R2': 15,
  '多方辩论 R3': 16, '空方辩论 R3': 17, '多方辩论 R4': 18, '空方辩论 R4': 19,
  '中立方辩论裁判': 20, '观察员': 21, '催化事件探测': 22,
  '投资计划': 23, '交易方案': 24,
  '风险辩论 R1': 25, '风险辩论 R2': 26,
  '信息完整性校验': 27, '最终决策': 28,
}

/** Order for a stage label; unknown labels sort last. */
export function stageOrder(label: string | undefined): number {
  return STAGE_ORDER[label || ''] || 99
}
