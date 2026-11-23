import { defineStore } from 'pinia'
import { normalizeDiagView, parseDiagEvent, type DiagView } from '../utils/diagnosisFormat'
import { ref } from 'vue'

type Market = 'CN'

const apiBase = '/api'

let activeDiagES: EventSource | null = null
// 轮次 3：abort 关闭 ES 时等待帧此前永不 resolve（悬挂泄漏）——resolver 单点收口
let diagResolve: (() => void) | null = null

/**
 * 当前诊断状态。
 *
 * 正常完成时就是完整的 {@link DiagView}；失败态（SSE error / 结果解析失败 / 连接中断）
 * 只带 `error`/`help`，其余字段缺省——所以这里用 Partial 包一层，而不是可辨识联合：
 * 模板里大量 `diagStore.diagnosis.x` 的访问靠 v-if 守卫，联合类型在模板里无法收窄。
 */
export interface DiagState extends Partial<DiagView> {
  /** 非空表示失败态（此时其余字段可缺）。 */
  error?: string
  help?: string
}

/** 诊股历史条目（/api/analysis/{code}/history 的 history[] 原始记录）。 */
export interface DiagHistoryEntry {
  date?: string
  code?: string
  name?: string
  decision?: string
  confidence?: number
  position?: number
  /** 'dag'（正式）| 'pm-loop'（快速分析）——历史表按它标记类型。 */
  orchestration?: string
  /** 后端记录还有其它字段（analystReports 等），原样透传。 */
  [key: string]: unknown
}

export const useDiagnosisStore = defineStore('diagnosis', () => {
  const diagnosis = ref<DiagState | null>(null)
  const diagLoading = ref(false)
  const diagProgress = ref(0)
  const diagLabel = ref('')
  const diagStages = ref<
    { label: string; status: string; progress: number; sentiment?: string; summary?: string }[]
  >([])
  const diagHistory = ref<DiagHistoryEntry[]>([])

  function mapResult(evt: unknown) {
    return normalizeDiagView(evt, 'live')
  }

  function abortDiagnosis() {
    try { activeDiagES?.close() } catch (_) { /* ignore */ }
    activeDiagES = null
    const r = diagResolve
    diagResolve = null
    r?.()
  }

  async function runDiagnosis(code: string, _activeMarket: Market, mode?: string, investStyle?: string) {
    if (diagLoading.value) return
    abortDiagnosis()
    diagLoading.value = true
    diagProgress.value = 0
    diagLabel.value = '启动中...'
    diagStages.value = []
    try {
      let streamUrl = `${apiBase}/analysis/${code}/stream`
      let sep = streamUrl.includes('?') ? '&' : '?'
      // 2026-11-16 路由切换：默认 quick（PM 编排，token 约 DAG 的 1/5）；
      // 显式传 mode=full/light 才走 DAG（可复现、含完整节点链与正式账本）
      streamUrl += sep + `mode=${mode || 'quick'}`; sep = '&'
      if (investStyle && investStyle !== 'value') streamUrl += sep + `investStyle=${investStyle}`
      await new Promise<void>((resolve) => {
        diagResolve = resolve
        const es = new EventSource(streamUrl)
        activeDiagES = es
        let received = false
        let lastError = ''   // 节点级失败归因（审计 F4：旧实现一律报"SSE 连接中断"）
        es.onmessage = (e) => {
          try {
            const evt = parseDiagEvent(JSON.parse(e.data))
            if (!evt) return
            diagProgress.value = evt.progress || 0
            diagLabel.value = evt.label || ''
            if (evt.node && evt.status && evt.label) {
              const idx = diagStages.value.findIndex((s) => s.label === evt.label)
              const extra = evt.extra || {}
              const stage = {
                label: evt.label,
                status: evt.status,
                progress: evt.progress,
                // extra 是动态 JSON（unknown）：只认字符串，其余按缺省处理
                sentiment: typeof extra.sentiment === 'string' ? extra.sentiment : '',
                summary: typeof extra.summary === 'string' ? extra.summary : '',
              }
              if (idx >= 0) {
                diagStages.value[idx] = stage
              } else if (evt.status === 'start') {
                diagStages.value.push(stage)
              }
            }
            if (evt.status === 'error' && evt.node) {
              lastError = `${evt.label || evt.node}: ${evt.message || '失败'}`
            }
            if (evt.status === 'result' && evt.extra) {
              received = true
              try {
                diagnosis.value = mapResult(evt.extra)
              } catch (err) {
                diagnosis.value = { error: '结果解析失败', help: String(err) }
              }
              es.close()
              diagResolve = null
              resolve()
            }
          } catch (_) { /* ignore parse errors on non-result events */ }
        }
        es.onerror = async () => {
          if (!received) {
            if (lastError) {
              diagnosis.value = { error: '诊断节点失败', help: lastError }
            } else {
              diagnosis.value = { error: 'SSE 连接中断', help: '请重试诊股（若该股票已有诊断在执行，等待完成后重试）' }
            }
          }
          es.close()
          diagResolve = null
          resolve()
        }
      })
    } catch (_) {
    } finally {
      activeDiagES = null
      diagLoading.value = false
      diagProgress.value = 0
      diagLabel.value = ''
    }
  }

  function cancelDiagnosis() {
    abortDiagnosis()
    if (diagLoading.value) {
      diagLoading.value = false
      diagProgress.value = 0
      diagLabel.value = ''
    }
  }

  async function fetchDiagHistory(code: string, style?: string) {
    try {
      const qs = style && style !== 'value' ? `&style=${encodeURIComponent(style)}` : ''
      const r = await fetch(`${apiBase}/analysis/${encodeURIComponent(code)}/history?limit=15${qs}`)
      const body = await r.json()
      // Endpoint returns {code, style, total, history:[...]} — keep the array.
      diagHistory.value = Array.isArray(body) ? body : (body?.history || [])
    } catch { diagHistory.value = [] }
  }

  /**
   * Hydrate the current diagnosis from a stored history entry, restoring the
   * full report (plan / trading plan / debates) rather than re-running the pipeline.
   */
  function loadHistoryEntry(entry: DiagHistoryEntry | null | undefined) {
    if (!entry) return
    diagnosis.value = normalizeDiagView(entry, 'history')
  }

  return {
    diagnosis,
    diagLoading,
    diagProgress,
    diagLabel,
    diagStages,
    diagHistory,
    mapResult,
    abortDiagnosis,
    runDiagnosis,
    cancelDiagnosis,
    fetchDiagHistory,
    loadHistoryEntry,
  }
})

