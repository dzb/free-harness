import { defineStore } from 'pinia'
import { ref } from 'vue'

export type Market = 'CN' | 'US' | 'HK'

export const useMarketStore = defineStore('market', () => {
  const quotes = ref<any[]>([])
  const kline = ref<any[]>([])
  const signals = ref<any[]>([])
  const diagnosis = ref<any>(null)
  const diagLoading = ref(false)
  const diagProgress = ref(0)
  const diagLabel = ref('')
  const diagStages = ref<{label:string, status:string, progress:number}[]>([])
  const loading = ref(false)
  const activeMarket = ref<Market>('CN')
  const apiBase = 'http://localhost:8080/api'

  // ── CN (A-share) ──────────────────────────────────────
  const CN_WATCHLIST = ['600519', '000858', '688017', '601318', '600036',
    '000333', '002475', '300750', '603259', '600809']

  // ── US ────────────────────────────────────────────────
  const US_WATCHLIST = ['AAPL', 'TSLA', 'MSFT', 'GOOGL', 'NVDA',
    'META', 'AMZN', 'BABA', 'NIO', 'JD']

  // ── HK ────────────────────────────────────────────────
  const HK_WATCHLIST = ['00700', '09988', '00388', '00941', '01810',
    '02318', '09618', '02015', '09888', '09626']

  function watchlistFor(m: Market): string[] {
    return m === 'US' ? US_WATCHLIST : m === 'HK' ? HK_WATCHLIST : CN_WATCHLIST
  }

  // ── Quote fetching ────────────────────────────────────
  async function fetchQuotes(market?: Market) {
    const m = market || activeMarket.value
    loading.value = true
    try {
      if (m === 'US') {
        const r = await fetch(`${apiBase}/us/watchlist`)
        quotes.value = await r.json()
      } else if (m === 'HK') {
        const r = await fetch(`${apiBase}/hk/watchlist`)
        quotes.value = await r.json()
      } else {
        const codes = CN_WATCHLIST.join(',')
        const r = await fetch(`${apiBase}/quotes/batch?codes=${codes}`)
        quotes.value = Object.values(await r.json())
      }
    } finally { loading.value = false }
  }

  // ── K-line ────────────────────────────────────────────
  async function fetchKLine(code: string, market?: Market) {
    const m = market || activeMarket.value
    if (m === 'US') {
      const r = await fetch(`${apiBase}/us/kline/${code}?num=120`)
      kline.value = await r.json()
    } else if (m === 'HK') {
      const r = await fetch(`${apiBase}/hk/kline/${code}?range=6mo`)
      kline.value = await r.json()
    } else {
      const r = await fetch(`${apiBase}/quote/${code}/kline?days=120`)
      kline.value = await r.json()
    }
  }

  // ── Screener ──────────────────────────────────────────
  async function runScreener() {
    const r = await fetch(`${apiBase}/screen`)
    signals.value = await r.json()
  }

  // ── Diagnosis ─────────────────────────────────────────
  const ALL_STAGES = [
    '数据采集','技术分析','基本面分析','情绪分析','新闻分析',
    '政策分析','解禁监控','游资追踪','研报综合','多方辩论','空方辩论','投资决策'
  ]

  async function runDiagnosis(code: string) {
    diagLoading.value = true
    diagProgress.value = 0
    diagLabel.value = '启动中...'
    diagStages.value = ALL_STAGES.map(s => ({label:s, status:'pending', progress:0}))
    try {
      const m = activeMarket.value
      let streamUrl: string
      if (m === 'US') streamUrl = `${apiBase}/us/diagnosis/${code}/stream`
      else if (m === 'HK') streamUrl = `${apiBase}/hk/diagnosis/${code}/stream`
      else streamUrl = `${apiBase}/diagnosis/${code}/stream`
      await new Promise<void>((resolve) => {
        const es = new EventSource(streamUrl)
        let received = false
        es.onmessage = (e) => {
          try {
            const evt = JSON.parse(e.data)
            diagProgress.value = evt.progress || 0
            diagLabel.value = evt.label || ''
            if (evt.node && evt.status && evt.label) {
              const idx = diagStages.value.findIndex(s => s.label === evt.label)
              const extra = evt.extra || {}
              const stage = {
                label: evt.label, status: evt.status, progress: evt.progress,
                sentiment: extra.sentiment || '',
                summary: extra.summary || '',
              }
              if (idx >= 0) {
                diagStages.value[idx] = stage
              } else if (evt.status === 'start') {
                diagStages.value.push(stage)
              }
            }
            if (evt.status === 'result' && evt.extra) {
              received = true
              diagnosis.value = {
                ticker: evt.extra.ticker,
                tickerName: evt.extra.tickerName,
                date: evt.extra.date,
                decision: evt.extra.decision,
                confidence: parseFloat(evt.extra.confidence) || 0,
                position: parseFloat(evt.extra.position) || 0,
                reasoning: evt.extra.reasoning,
                analystReports: JSON.parse(evt.extra.analystReportsJson || '[]'),
                debateSummary: evt.extra.debateSummary,
                investmentPlan: evt.extra.investmentPlan || '',
                tradingPlan: evt.extra.tradingPlan || '',
                riskDebateSummary: evt.extra.riskDebateSummary || '',
              }
              es.close()
              resolve()
            }
          } catch (_) {}
        }
        es.onerror = async () => {
          if (!received) {
            // Try to fetch the error as JSON (non-stream 503 response)
            try {
              const r = await fetch(streamUrl.replace('/stream', ''))
              const err = await r.json()
              diagnosis.value = { error: err.error, help: err.help }
            } catch (_) {
              diagnosis.value = { error: '诊股服务不可用', help: '请检查 LLM 配置或稍后重试' }
            }
          }
          es.close()
          resolve()
        }
      })
    } catch (_) {
    } finally {
      diagLoading.value = false
      diagProgress.value = 0
      diagLabel.value = ''
    }
  }

  // ── Data collection ───────────────────────────────────
  async function collectData() {
    const r = await fetch(`${apiBase}/data/collect`, { method: 'POST' })
    return await r.json()
  }

  // ── Event notifications (SSE from EventBus) ────────────
  const notifications = ref<{type:string, message:string, time:number}[]>([])
  let eventSource: EventSource | null = null

  function connectEvents() {
    if (eventSource) eventSource.close()
    eventSource = new EventSource(`${apiBase}/events/stream`)
    eventSource.onmessage = (e) => {
      try {
        const evt = JSON.parse(e.data)
        let message = ''
        if (evt.type === 'collect:progress')
          message = `采集进度: ${evt.code} (${evt.current}/${evt.total})`
        else if (evt.type === 'collect:done')
          message = `采集完成: ${evt.collected} 条`
        else if (evt.type === 'diagnosis:done')
          message = `${evt.code} 诊断完成: ${evt.decision} (${evt.confidence}%)`
        else if (evt.type === 'diagnosis:failed')
          message = `${evt.code} 诊断失败: ${evt.error}`
        else return // skip heartbeats and other events
        notifications.value.unshift({ type: evt.type, message, time: Date.now() })
        if (notifications.value.length > 10) notifications.value.pop()
      } catch (_) {}
    }
    eventSource.onerror = () => {
      eventSource?.close()
      eventSource = null
      setTimeout(connectEvents, 10000) // reconnect after 10s
    }
  }

  // ── Market switching ──────────────────────────────────
  function switchMarket(market: Market) {
    activeMarket.value = market
    quotes.value = []
    kline.value = []
    signals.value = []
    diagnosis.value = null
    fetchQuotes(market)
  }

  return {
    quotes, kline, signals, diagnosis, diagLoading, diagProgress, diagLabel, diagStages,
    loading, activeMarket,
    notifications, connectEvents,
    fetchQuotes, fetchKLine, runScreener, runDiagnosis, collectData, switchMarket,
    CN_WATCHLIST, US_WATCHLIST, HK_WATCHLIST, watchlistFor,
  }
})
