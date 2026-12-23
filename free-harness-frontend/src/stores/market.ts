import { defineStore } from 'pinia'
import { ref } from 'vue'

export type Market = 'CN'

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

/** 行情行（自选股行情表；数值字段可能是 null/缺失）。 */
export interface QuoteRow {
  code: string
  ticker?: string
  name?: string
  curPrice?: number | null
  lastClose?: number | null
  pe?: number | null
  peTtm?: number | null
  pb?: number | null
  totalValue?: number | null
}

/** 日线一根（/api/quote/{code}/kline；图与派生指标共用）。 */
export interface KLineBar {
  date: string
  open: number
  high: number
  low: number
  close: number
  volume?: number
}

/** 选股信号行（/api/screen 的 stocks[] 与 MA 金叉信号的同一形状）。 */
export interface SignalRow {
  code: string
  signal?: string
  score?: number | null
  reason?: string | null
}

export const useMarketStore = defineStore('market', () => {
  const quotes = ref<QuoteRow[]>([])
  const kline = ref<KLineBar[]>([])
  const signals = ref<SignalRow[]>([])
  const loading = ref(false)
  const quoteError = ref<string | null>(null)   // 行情失败/超时的可重试提示
  const activeMarket = ref<Market>('CN')
  const selectedCode = ref('')     // 当前选中的股票代码,HomeView/AppHeader 共享
  const apiBase = '/api'

  // ── Watchlist (fetched from backend, with fallback) ────
  const watchlistCache = ref<Record<string, string[]>>({})

  async function loadWatchlist(market: Market): Promise<string[]> {
    try {
      const { useAccountStore } = await import('./account')
      const account = useAccountStore()
      const r = await fetch(`/api/watchlist/${market}?${account.qs()}`)
      const data = await r.json()
      const stocks = (data.stocks || []) as string[]
      watchlistCache.value[market] = stocks
      return stocks
    } catch {
      return watchlistCache.value[market] || []
    }
  }

  // ── Quote fetching ────────────────────────────────────

  // 竞态守卫单源（轮次 2 去重：quotes/kline/search 三处曾各写一份自增序号+回写校验）。
  // 语义（审计 A4）：快速切换时慢请求的后响应不得覆盖新结果。
  function raceGuard() {
    let seq = 0
    return { next: () => ++seq, fresh: (s: number) => s === seq }
  }
  const quotesRace = raceGuard()
  async function fetchQuotes(market?: Market) {
    const m = market || activeMarket.value
    const seq = quotesRace.next()
    loading.value = true
    quoteError.value = null
    // 20s 上界：报价接口再慢也不能让首页转圈无限久（历史故障：
    // 远端财报超时把整批报价拖到 20s+，用户只看到空表 + 永久 loading）。
    const ctrl = new AbortController()
    const timer = setTimeout(() => ctrl.abort(), 20_000)
    try {
      const codes = await loadWatchlist(m)
      if (!codes.length) {
        // 自选清空是合法态(批3) — 直接空列表收工, 不再空手调 /quotes/batch
        // 把 {"error":"codes required"} 当行情数据渲染
        if (quotesRace.fresh(seq)) { quotes.value = []; loading.value = false }
        return
      }
      const r = await fetch(`${apiBase}/quotes/batch?codes=${codes.map(encodeURIComponent).join(',')}`,
        { signal: ctrl.signal })
      if (!r.ok) throw new Error(`quotes ${r.status}`)
      const data = Object.values(await r.json() as Record<string, unknown>)
      if (!quotesRace.fresh(seq)) return
      quotes.value = data as QuoteRow[]
      quoteError.value = null
    } catch (e: any) {
      if (!quotesRace.fresh(seq)) return
      // 失败不清空已有行情：保留上一轮快照，避免刷新时表格闪空
      quoteError.value = e?.name === 'AbortError'
        ? '行情请求超时（20 秒），可能是数据源较慢'
        : '行情暂时取不到，请检查网络或稍后重试'
    } finally {
      clearTimeout(timer)
      if (quotesRace.fresh(seq)) loading.value = false
    }
  }

  // ── K-line ────────────────────────────────────────────
  const klineRace = raceGuard()
  async function fetchKLine(code: string, _market?: Market) {
    const seq = klineRace.next()
    try {
      const r = await fetch(`${apiBase}/quote/${encodeURIComponent(code)}/kline?bars=250`)
      if (!r.ok) throw new Error(`kline ${r.status}`)
      const data = await r.json()
      if (klineRace.fresh(seq)) kline.value = data as KLineBar[]
    } catch { if (klineRace.fresh(seq)) kline.value = [] }
  }

  // ── Screener ──────────────────────────────────────────
  async function runScreener() {
    try {
      const r = await fetch(`${apiBase}/screen`)
      if (!r.ok) { signals.value = []; return }
      const data = await r.json()
      // /api/screen returns an envelope {criteria, matched, stocks, ...};
      // keep accepting a bare array for old cached clients/tests.
      signals.value = Array.isArray(data) ? data : (data?.stocks ?? [])
    } catch {
      signals.value = []
    }
  }

  // ── Data collection ───────────────────────────────────
  // ── Watchlist management ─────────────────────────────
  async function postWatchlist(market: Market, codes: string[]): Promise<boolean> {
    // 先远端后本地（审计 B1）：POST 失败不得污染内存缓存 — 否则 UI 与服务端永久分叉
    try {
      const { useAccountStore } = await import('./account')
      const account = useAccountStore()
      const r = await fetch(`/api/watchlist/${market}?stocks=${codes.map(encodeURIComponent).join(',')}&${account.qs()}`, { method: 'POST' })
      if (!r.ok) return false
      watchlistCache.value[market] = [...codes]
      fetchQuotes(market)
      return true
    } catch { return false }
  }

  async function addToWatchlist(market: Market, code: string) {
    const current = await loadWatchlist(market)
    if (current.includes(code)) return
    await postWatchlist(market, [...current, code])
  }

  async function removeFromWatchlist(market: Market, code: string) {
    const current = (await loadWatchlist(market)).filter(c => c !== code)
    await postWatchlist(market, current)   // 空数组 = stocks= 显式清空（后端已支持）
  }

  // ── Stock search ──────────────────────────────────────
  const searchResults = ref<StockIdentity[]>([])

  const searchRace = raceGuard()
  async function searchStocks(query: string) {
    if (!query || query.length < 1) { searchRace.next(); searchResults.value = []; return }
    const seq = searchRace.next()
    try {
      const r = await fetch(`/api/search?q=${encodeURIComponent(query)}&limit=8`)
      if (!r.ok) throw new Error(`search ${r.status}`)
      const data = await r.json()
      if (searchRace.fresh(seq)) searchResults.value = (data.results || []) as StockIdentity[]
    } catch { if (searchRace.fresh(seq)) searchResults.value = [] }
  }

  // ── Market switching ──────────────────────────────────

  return {
    quotes, kline, signals, loading, quoteError, activeMarket, selectedCode, searchResults,
    loadWatchlist, fetchQuotes, fetchKLine, runScreener,
    addToWatchlist, removeFromWatchlist, searchStocks,
  }
})
