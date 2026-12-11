/**
 * 诊断流/结果的前端单源（轮次 2 重复治理）。
 *
 * 此前三份职责相近实现各自漂移：
 * - SSE 事件解析：ChatView.startDiagnosisProgress 与 stores/diagnosis.runDiagnosis
 *   各自解析同一种后端事件流（node/status/label/progress/extra）
 * - 诊断视图归一：store.mapResult（实时字段名）与 store.loadHistoryEntry（历史字段名）
 * - 报告文本：ChatView.formatDiagnosisReport 与 formatDiagnosisReportFromEvent
 */
/** 动态 JSON 对象（后端 payload 的未知字段容器）。 */
export type JsonRecord = Record<string, unknown>

/** unknown → 普通对象；非对象（含数组/null）返回 null。 */
function asRecord(v: unknown): JsonRecord | null {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as JsonRecord) : null
}

/** 原样字符串化；null/undefined → undefined（保留 `x ?? default` 语义）。 */
function strOrUndef(v: unknown): string | undefined {
  return v == null ? undefined : String(v)
}

export interface DiagEvent {
  node: string
  status: string
  label: string
  progress: number
  message: string
  /** 节点附加字段（sentiment/summary 等，形状随节点不同）。 */
  extra: JsonRecord
}

/** SSE data: 行 → 归一事件（两消费端共用）。非诊断事件返回 null。 */
export function parseDiagEvent(raw: unknown): DiagEvent | null {
  const r = asRecord(raw)
  if (!r) return null
  return {
    node: strOrUndef(r.node) ?? '',
    status: strOrUndef(r.status) ?? '',
    label: strOrUndef(r.label) ?? strOrUndef(r.message) ?? '',
    progress: typeof r.progress === 'number' ? r.progress : 0,
    message: strOrUndef(r.message) ?? '',
    extra: asRecord(r.extra) ?? {},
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
  sessionId?: string
  /** SAEP 事件名（如 message.delta / tool.start / run.result）；旧事件可能没有。 */
  event?: string
  /** SAEP 分组标识：同一轮正文/思考/工具共享 reasonId。 */
  reasonId?: string
  taskId?: string
  /** SAEP 原始载荷，兼容未知事件透传。 */
  payload?: JsonRecord
  runId?: string
  index?: number
  callId?: string
  blockType?: string
  tool?: string
  title?: string
  argsView?: string
  argsSummary?: string
  summary?: string
  elapsedMs?: number
  isError?: boolean
  toolStatus?: string
  text?: string
  prompt?: number
  cacheHit?: number
  completion?: number
  /** result 事件的载荷（形状随 type 变化，消费端自行窄化）。 */
  data?: unknown
  condition?: string
  message?: string
  /** 未知字段透传：后端会加事件字段，消费端按需读取。 */
  [extra: string]: unknown
}

/** chat SSE data → 归一事件（SAEP 信封 + 旧扁平字段兼容）。非对象返回 null。 */
export function parseChatEvent(raw: unknown): ChatStreamEvent | null {
  const r = asRecord(raw)
  if (!r) return null
  const payload = asRecord(r.payload) ?? {}
  const event = strOrUndef(r.event)
  // 旧客户端/旧 TUI 事件没有 event 字段：透传全部字段，只归一 status。
  // payload 不整体展开，避免它覆盖信封的 runId/sessionId/reasonId。
  const ev = { ...r } as ChatStreamEvent
  ev.event = event
  ev.sessionId = strOrUndef(r.sessionId)
  ev.reasonId = strOrUndef(r.reasonId) ?? strOrUndef(r.runId)
  ev.taskId = strOrUndef(r.taskId)
  ev.payload = payload
  ev.status = strOrUndef(r.status) ?? ''

  if (!event) return ev
  switch (event) {
    case 'system.reset':
      ev.status = 'reset'
      break
    case 'system.start':
      ev.status = 'start'
      break
    case 'system.done':
      ev.status = 'done'
      break
    case 'message.start':
      ev.status = 'block_start'
      ev.blockType = 'text'
      ev.index = Number(payload.index ?? 0)
      break
    case 'message.delta':
      ev.status = 'block_delta'
      ev.index = Number(payload.index ?? 0)
      ev.text = strOrUndef(payload.delta) ?? strOrUndef(r.text) ?? ''
      break
    case 'tool.start':
      ev.status = 'block_start'
      ev.blockType = 'tool_use'
      ev.index = Number(payload.index ?? 0)
      ev.callId = strOrUndef(payload.callId)
      ev.tool = strOrUndef(payload.name) ?? ''
      ev.argsSummary = strOrUndef(payload.args) ?? ''
      break
    case 'tool.end':
      ev.status = 'block_start'
      ev.blockType = 'tool_result'
      ev.index = Number(payload.index ?? 0)
      ev.callId = strOrUndef(payload.callId)
      ev.tool = strOrUndef(payload.name) ?? ''
      ev.summary = strOrUndef(payload.result) ?? ''
      ev.elapsedMs = Number(payload.elapsedMs ?? 0)
      ev.toolStatus = strOrUndef(payload.toolStatus) ?? strOrUndef(r.toolStatus)
      ev.isError = payload.isError === true || (ev.toolStatus != null && ev.toolStatus !== 'OK')
      break
    case 'usage.update':
      ev.status = 'usage'
      ev.prompt = Number(payload.prompt ?? 0)
      ev.cacheHit = Number(payload.cacheHit ?? 0)
      ev.completion = Number(payload.completion ?? 0)
      break
    case 'run.result':
      ev.status = 'result'
      ev.data = payload.data
      break
    case 'run.error':
      ev.status = 'error'
      ev.message = strOrUndef(payload.message)
      ev.condition = strOrUndef(payload.condition)
      break
    default:
      // 未识别的新事件：保留旧 status（若有）与 event/payload 供后续消费。
  }
  return ev
}

/** 分析师报告条目（result 的 analystReports JSON）。 */
export interface AnalystReportView {
  role: string
  summary: string
  /** 'bullish' | 'bearish' | 其它 → 中性 */
  sentiment: string
  confidence?: number
}

export interface DiagView {
  ticker: string; tickerName: string; date: string
  decision: string; confidence: number; position: number
  reasoning: string; analystReports: AnalystReportView[]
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
export function normalizeDiagView(src: unknown, variant: 'live' | 'history'): DiagView {
  const e: JsonRecord = asRecord(src) ?? {}
  const reportsField = variant === 'live' ? 'analystReportsJson' : 'analystReports'
  let analystReports: AnalystReportView[] = []
  try {
    const parsed: unknown = JSON.parse(strOrUndef(e[reportsField]) || '[]')
    // JSON.parse 的结果形状不可知；数组即视为报告列表（字段缺失由渲染侧兜底）
    if (Array.isArray(parsed)) analystReports = parsed as AnalystReportView[]
  } catch (_) { /* 损坏 JSON → 空 */ }
  return {
    ticker: (variant === 'live' ? strOrUndef(e.ticker) : strOrUndef(e.code)) ?? '',
    tickerName: (variant === 'live' ? strOrUndef(e.tickerName) : strOrUndef(e.name)) ?? '',
    date: strOrUndef(e.date) ?? '',
    decision: strOrUndef(e.decision) ?? 'HOLD',
    confidence: parseFloat(strOrUndef(e.confidence) ?? '') || 0,
    position: parseFloat(strOrUndef(e.position) ?? '') || 0,
    reasoning: strOrUndef(e.reasoning) ?? '',
    analystReports,
    debateSummary: strOrUndef(e.debateSummary) || '',
    investmentPlan: strOrUndef(e.investmentPlan) || '',
    tradingPlan: strOrUndef(e.tradingPlan) || '',
    riskDebateSummary: strOrUndef(e.riskDebateSummary) || '',
    industry: strOrUndef(e.industry) || '',
    board: strOrUndef(e.board) || '',
    area: strOrUndef(e.area) || '',
    conceptTags: strOrUndef(e.conceptTags) || '',
    keyFactor: strOrUndef(e.keyFactor) || '',
    dissentRuling: strOrUndef(e.dissentRuling) || '',
    invalidation: strOrUndef(e.invalidation) || '',
    confidenceBasis: strOrUndef(e.confidenceBasis) || '',
    failedNodes: (strOrUndef(e.failedNodes) || '').split(',').filter(Boolean),
    degraded: e.degraded === true || e.degraded === 'true',
    fromHistory: variant === 'history',
    orchestration: strOrUndef(e.orchestration) || 'dag',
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
