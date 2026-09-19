import { defineStore } from 'pinia'
import { ref } from 'vue'

type Market = 'CN' | 'US' | 'HK'

const apiBase = '/api'

let activeDiagES: EventSource | null = null

export const useDiagnosisStore = defineStore('diagnosis', () => {
  const diagnosis = ref<any>(null)
  const diagLoading = ref(false)
  const diagProgress = ref(0)
  const diagLabel = ref('')
  const diagStages = ref<
    { label: string; status: string; progress: number; sentiment?: string; summary?: string }[]
  >([])
  const diagHistory = ref<any[]>([])

  function mapResult(evt: any) {
    let analystReports = []
    try { analystReports = JSON.parse(evt.analystReportsJson || '[]') } catch (_) {}
    return {
      ticker: evt.ticker,
      tickerName: evt.tickerName,
      date: evt.date,
      decision: evt.decision,
      confidence: parseFloat(evt.confidence) || 0,
      position: parseFloat(evt.position) || 0,
      reasoning: evt.reasoning,
      analystReports,
      debateSummary: evt.debateSummary,
      investmentPlan: evt.investmentPlan || '',
      tradingPlan: evt.tradingPlan || '',
      riskDebateSummary: evt.riskDebateSummary || '',
      industry: evt.industry || '',
      board: evt.board || '',
      area: evt.area || '',
      conceptTags: evt.conceptTags || '',
      keyFactor: evt.keyFactor || '',
      dissentRuling: evt.dissentRuling || '',
      invalidation: evt.invalidation || '',
      confidenceBasis: evt.confidenceBasis || '',
      failedNodes: (evt.failedNodes || '').split(',').filter(Boolean),
      degraded: evt.degraded === 'true',
    }
  }

  function abortDiagnosis() {
    try { activeDiagES?.close() } catch (_) { /* ignore */ }
    activeDiagES = null
  }

  async function runDiagnosis(code: string, activeMarket: Market, mode?: string, investStyle?: string) {
    if (diagLoading.value) return
    abortDiagnosis()
    diagLoading.value = true
    diagProgress.value = 0
    diagLabel.value = '启动中...'
    diagStages.value = []
    try {
      let streamUrl: string
      if (activeMarket === 'US') streamUrl = `${apiBase}/us/analysis/${code}/stream`
      else if (activeMarket === 'HK') streamUrl = `${apiBase}/hk/analysis/${code}/stream`
      else streamUrl = `${apiBase}/analysis/${code}/stream`
      let sep = streamUrl.includes('?') ? '&' : '?'
      if (mode && mode !== 'full') { streamUrl += sep + `mode=${mode}`; sep = '&' }
      if (investStyle && investStyle !== 'value') streamUrl += sep + `investStyle=${investStyle}`
      await new Promise<void>((resolve) => {
        const es = new EventSource(streamUrl)
        activeDiagES = es
        let received = false
        let lastError = ''   // 节点级失败归因（审计 F4：旧实现一律报"SSE 连接中断"）
        es.onmessage = (e) => {
          try {
            const evt = JSON.parse(e.data)
            diagProgress.value = evt.progress || 0
            diagLabel.value = evt.label || ''
            if (evt.node && evt.status && evt.label) {
              const idx = diagStages.value.findIndex((s) => s.label === evt.label)
              const extra = evt.extra || {}
              const stage = {
                label: evt.label,
                status: evt.status,
                progress: evt.progress,
                sentiment: extra.sentiment || '',
                summary: extra.summary || '',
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
  function loadHistoryEntry(entry: any) {
    if (!entry) return
    let analystReports = []
    try { analystReports = JSON.parse(entry.analystReports || '[]') } catch (_) {}
    diagnosis.value = {
      ticker: entry.code,
      tickerName: entry.name,
      date: entry.date,
      decision: entry.decision,
      confidence: parseFloat(entry.confidence) || 0,
      position: parseFloat(entry.position) || 0,
      reasoning: entry.reasoning,
      analystReports,
      debateSummary: entry.debateSummary || '',
      investmentPlan: entry.investmentPlan || '',
      tradingPlan: entry.tradingPlan || '',
      riskDebateSummary: entry.riskDebateSummary || '',
      industry: entry.industry || '',
      board: entry.board || '',
      area: entry.area || '',
      conceptTags: entry.conceptTags || '',
      keyFactor: entry.keyFactor || '',
      dissentRuling: entry.dissentRuling || '',
      invalidation: entry.invalidation || '',
      confidenceBasis: entry.confidenceBasis || '',
      fromHistory: true,
    }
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

export { activeDiagES }
