import { defineStore } from 'pinia'
import { ref } from 'vue'

export type Market = 'CN' | 'US' | 'HK'

/** 轻量级股票管线标识 — 对应 Java StockIdentity。 */
export interface StockIdentity {
  code: string
  name: string
  market: string
}

/** 股票完整参考数据 — 对应 Java StockInfo。 */
export interface StockInfo {
  identity: StockIdentity
  exchange: string
  board: string
  area: string
  industry: string | null
  conceptTags: string[]
}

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
  const apiBase = '/api'

  // ── Watchlist (fetched from backend, with fallback) ────
  const watchlistCache = ref<Record<string, string[]>>({})

  async function loadWatchlist(market: Market): Promise<string[]> {
    try {
      const r = await fetch(`/api/watchlist/${market}`)
      const data = await r.json()
      const stocks = (data.stocks || []) as string[]
      watchlistCache.value[market] = stocks
      return stocks
    } catch {
      return watchlistCache.value[market] || []
    }
  }

  // ── Quote fetching ────────────────────────────────────
  async function fetchQuotes(market?: Market) {
    const m = market || activeMarket.value
    loading.value = true
    try {
      const codes = await loadWatchlist(m)
      if (m === 'US') {
        const r = await fetch(`${apiBase}/us/quotes/batch?codes=${codes.join(',')}`)
        quotes.value = await r.json()
      } else if (m === 'HK') {
        const r = await fetch(`${apiBase}/hk/quotes/batch?codes=${codes.join(',')}`)
        quotes.value = await r.json()
      } else {
        const r = await fetch(`${apiBase}/quotes/batch?codes=${codes.join(',')}`)
        quotes.value = Object.values(await r.json())
      }
    } finally { loading.value = false }
  }

  // ── K-line ────────────────────────────────────────────
  async function fetchKLine(code: string, market?: Market) {
    const m = market || activeMarket.value
    try {
      let r: Response
      if (m === 'US') r = await fetch(`${apiBase}/us/kline/${code}?bars=120`)
      else if (m === 'HK') r = await fetch(`${apiBase}/hk/kline/${code}?range=6mo`)
      else r = await fetch(`${apiBase}/quote/${code}/kline?bars=250`)
      if (!r.ok) { kline.value = []; return }
      kline.value = await r.json()
    } catch { kline.value = [] }
  }

  // ── Screener ──────────────────────────────────────────
  async function runScreener() {
    const r = await fetch(`${apiBase}/screen`)
    signals.value = await r.json()
  }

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
    }
  }

  // ── Diagnosis ─────────────────────────────────────────

  let activeDiagES: EventSource | null = null

  function abortDiagnosis() {
    try { activeDiagES?.close() } catch (_) { /* ignore */ }
    activeDiagES = null
  }

  async function runDiagnosis(code: string, market?: Market, mode?: string, investStyle?: string) {
    if (diagLoading.value) return  // guard: prevent re-entry
    abortDiagnosis()               // clean up any stale connection
    diagLoading.value = true
    diagProgress.value = 0
    diagLabel.value = '启动中...'
    diagStages.value = [] // SSE events populate dynamically
    try {
      const m = market || activeMarket.value
      let streamUrl: string
      if (m === 'US') streamUrl = `${apiBase}/us/analysis/${code}/stream`
      else if (m === 'HK') streamUrl = `${apiBase}/hk/analysis/${code}/stream`
      else streamUrl = `${apiBase}/analysis/${code}/stream`
      let sep = streamUrl.includes('?') ? '&' : '?'
      if (mode && mode !== 'full') { streamUrl += sep + `mode=${mode}`; sep = '&' }
      if (investStyle && investStyle !== 'valueContrarian') streamUrl += sep + `investStyle=${investStyle}`
      await new Promise<void>((resolve) => {
        const es = new EventSource(streamUrl)
        activeDiagES = es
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
            diagnosis.value = { error: 'SSE 连接中断', help: '请重试诊股' }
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

  /** Cancel a running diagnosis — safe to call from UI cleanup. */
  function cancelDiagnosis() {
    abortDiagnosis()
    if (diagLoading.value) {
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
        else if (evt.type === 'analysis:done')
          message = `${evt.code} 诊断完成: ${evt.decision} (${evt.confidence}%)`
        else if (evt.type === 'analysis:failed')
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

  // ── Watchlist management ─────────────────────────────
  async function addToWatchlist(market: Market, code: string) {
    const current = await loadWatchlist(market)
    if (current.includes(code)) return
    current.push(code)
    await fetch(`/api/watchlist/${market}?stocks=${current.join(',')}`, { method: 'POST' })
    watchlistCache.value[market] = current
    fetchQuotes(market)
  }

  async function removeFromWatchlist(market: Market, code: string) {
    const current = (await loadWatchlist(market)).filter(c => c !== code)
    await fetch(`/api/watchlist/${market}?stocks=${current.join(',')}`, { method: 'POST' })
    watchlistCache.value[market] = current
    fetchQuotes(market)
  }

  // ── Stock search ──────────────────────────────────────
  const searchResults = ref<StockIdentity[]>([])

  async function searchStocks(query: string) {
    if (!query || query.length < 1) { searchResults.value = []; return }
    try {
      const r = await fetch(`/api/search?q=${encodeURIComponent(query)}&limit=8`)
      const data = await r.json()
      searchResults.value = (data.results || []) as any[]
    } catch { searchResults.value = [] }
  }

  // ── Diagnosis history ──────────────────────────────
  const diagHistory = ref<any[]>([])

  async function fetchDiagHistory(code: string) {
    try {
      const r = await fetch(`/api/analysis/${code}/history?limit=15`)
      diagHistory.value = await r.json()
    } catch { diagHistory.value = [] }
  }

  // ── Market switching ──────────────────────────────────
  function switchMarket(market: Market) {
    if (diagLoading.value) return  // guard: don't switch during diagnosis
    activeMarket.value = market
    quotes.value = []
    kline.value = []
    signals.value = []
    diagnosis.value = null
    fetchQuotes(market)
  }

  return {
    quotes, kline, signals, diagnosis, diagLoading, diagProgress, diagLabel, diagStages,
    loading, activeMarket, searchResults,
    notifications, connectEvents, loadWatchlist,
    fetchQuotes, fetchKLine, runScreener, runDiagnosis, collectData, switchMarket,
    addToWatchlist, removeFromWatchlist, searchStocks,
    diagHistory, fetchDiagHistory,
    cancelDiagnosis, abortDiagnosis,
  }
})
