/**
 * 诊断流/结果的前端单源（轮次 2 重复治理）。
 *
 * 此前三份职责相近实现各自漂移：
 * - SSE 事件解析：ChatView.startDiagnosisProgress 与 stores/diagnosis.runDiagnosis
 *   各自解析同一种后端事件流（node/status/label/progress/extra）
 * - 诊断视图归一：store.mapResult（实时字段名）与 store.loadHistoryEntry（历史字段名）
 * - 报告文本：ChatView.formatDiagnosisReport 与 formatDiagnosisReportFromEvent
 */
export interface DiagEvent {
  node: string
  status: string
  label: string
  progress: number
  message: string
  extra: Record<string, any>
}

/** SSE data: 行 → 归一事件（两消费端共用）。非诊断事件返回 null。 */
export function parseDiagEvent(raw: any): DiagEvent | null {
  if (!raw || typeof raw !== 'object') return null
  return {
    node: raw.node ?? '',
    status: raw.status ?? '',
    label: raw.label ?? raw.message ?? '',
    progress: typeof raw.progress === 'number' ? raw.progress : 0,
    message: raw.message ?? '',
    extra: raw.extra ?? {},
  }
}

/**
 * chat SSE 事件（/api/chat/stream：block_start/block_delta/delta/usage/tool/
 * result/error…）——字段比 DiagEvent 宽，块序列/轨迹卡/用量/错误条件都在顶层。
 * 2026-11-18 类型治理（审计 P0-1）：此前 ChatView 直接把 parseDiagEvent 的
 * DiagEvent | null 按非空宽字段用——99 条 TS error 的主源。
 */
export interface ChatStreamEvent {
  status: string
  index?: number
  blockType?: string
  tool?: string
  argsSummary?: string
  summary?: string
  elapsedMs?: number
  text?: string
  prompt?: number
  cacheHit?: number
  completion?: number
  data?: any
  condition?: string
  message?: string
}

/** chat SSE data → 归一事件（未知字段透传）。非对象返回 null。 */
export function parseChatEvent(raw: any): ChatStreamEvent | null {
  if (!raw || typeof raw !== 'object') return null
  return { status: raw.status ?? '', ...raw }
}

export interface DiagView {
  ticker: string; tickerName: string; date: string
  decision: string; confidence: number; position: number
  reasoning: string; analystReports: any[]
  debateSummary: string; investmentPlan: string; tradingPlan: string
  riskDebateSummary: string
  industry: string; board: string; area: string; conceptTags: string
  keyFactor: string; dissentRuling: string; invalidation: string
  confidenceBasis: string
  failedNodes: string[]; degraded: boolean; fromHistory: boolean
  /** 执行形态：'dag'（正式，默认）| 'pm-loop'（快速分析）。见 R2 审计 A2。 */
  orchestration: string
}

/**
 * 诊断视图归一单源。
 * @param src      实时 result 事件 或 历史条目
 * @param variant  字段名约定：'live'（evt.ticker）| 'history'（entry.code）
 */
export function normalizeDiagView(src: any, variant: 'live' | 'history'): DiagView {
  const e = src ?? {}
  const reportsField = variant === 'live' ? 'analystReportsJson' : 'analystReports'
  let analystReports: any[] = []
  try { analystReports = JSON.parse(e[reportsField] || '[]') } catch (_) { /* 损坏 JSON → 空 */ }
  return {
    ticker: variant === 'live' ? e.ticker : e.code,
    tickerName: variant === 'live' ? e.tickerName : e.name,
    date: e.date ?? '',
    decision: e.decision ?? 'HOLD',
    confidence: parseFloat(e.confidence) || 0,
    position: parseFloat(e.position) || 0,
    reasoning: e.reasoning ?? '',
    analystReports,
    debateSummary: e.debateSummary || '',
    investmentPlan: e.investmentPlan || '',
    tradingPlan: e.tradingPlan || '',
    riskDebateSummary: e.riskDebateSummary || '',
    industry: e.industry || '',
    board: e.board || '',
    area: e.area || '',
    conceptTags: e.conceptTags || '',
    keyFactor: e.keyFactor || '',
    dissentRuling: e.dissentRuling || '',
    invalidation: e.invalidation || '',
    confidenceBasis: e.confidenceBasis || '',
    failedNodes: (e.failedNodes || '').split(',').filter(Boolean),
    degraded: e.degraded === true || e.degraded === 'true',
    fromHistory: variant === 'history',
    orchestration: e.orchestration || 'dag',
  }
}

/** 诊断结果 → 聊天消息文本（ChatView 单源；置信度统一按 0-100 显示）。 */
export function formatDiagText(v: DiagView): string {
  return [
    `【${v.ticker ? v.ticker + ' ' : ''}诊断结果】`,
    '',
    `决策：${v.decision}`,
    `置信度：${v.confidence <= 1 ? Math.round(v.confidence * 100) : Math.round(v.confidence)}%`,
    v.position > 0 ? `建议仓位：${v.position}%` : '',
    '',
    v.reasoning ? `分析摘要：${v.reasoning.substring(0, 300)}` : '',
    '',
    v.investmentPlan ? `投资计划：${v.investmentPlan}` : '',
    v.tradingPlan ? `交易方案：${v.tradingPlan}` : '',
  ].filter(Boolean).join('\n')
}
