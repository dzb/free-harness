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
  const loading = ref(false)
  const activeMarket = ref<Market>('CN')
  const selectedCode = ref('')     // 当前选中的股票代码,HomeView/AppHeader 共享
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
  // 竞态守卫（审计 A4）：快速切市场/切股时慢请求的后响应不得覆盖新结果 —
  // 每次请求领自增序号，回写前校验仍是最新。
  let quotesSeq = 0
  async function fetchQuotes(market?: Market) {
    const m = market || activeMarket.value
    const seq = ++quotesSeq
    loading.value = true
    try {
      const codes = await loadWatchlist(m)
      if (!codes.length) {
        // 自选清空是合法态(批3) — 直接空列表收工, 不再空手调 /quotes/batch
        // 把 {"error":"codes required"} 当行情数据渲染
        if (seq === quotesSeq) { quotes.value = []; loading.value = false }
        return
      }
      let data: unknown
      if (m === 'US') {
        const r = await fetch(`${apiBase}/us/quotes/batch?codes=${codes.map(encodeURIComponent).join(',')}`)
        if (!r.ok) throw new Error(`quotes ${r.status}`)
        data = await r.json()
      } else if (m === 'HK') {
        const r = await fetch(`${apiBase}/hk/quotes/batch?codes=${codes.map(encodeURIComponent).join(',')}`)
        if (!r.ok) throw new Error(`quotes ${r.status}`)
        data = await r.json()
      } else {
        const r = await fetch(`${apiBase}/quotes/batch?codes=${codes.map(encodeURIComponent).join(',')}`)
        if (!r.ok) throw new Error(`quotes ${r.status}`)
        data = Object.values(await r.json() as Record<string, unknown>)
      }
      if (seq !== quotesSeq) return
      quotes.value = data as any[]
    } catch {
      if (seq === quotesSeq) quotes.value = []
    } finally {
      if (seq === quotesSeq) loading.value = false
    }
  }

  // ── K-line ────────────────────────────────────────────
  let klineSeq = 0
  async function fetchKLine(code: string, market?: Market) {
    const m = market || activeMarket.value
    const seq = ++klineSeq
    try {
      let r: Response
      if (m === 'US') r = await fetch(`${apiBase}/us/kline/${encodeURIComponent(code)}?bars=120`)
      else if (m === 'HK') r = await fetch(`${apiBase}/hk/kline/${encodeURIComponent(code)}?range=6mo`)
      else r = await fetch(`${apiBase}/quote/${encodeURIComponent(code)}/kline?bars=250`)
      if (!r.ok) throw new Error(`kline ${r.status}`)
      const data = await r.json()
      if (seq === klineSeq) kline.value = data as any[]
    } catch { if (seq === klineSeq) kline.value = [] }
  }

  // ── Screener ──────────────────────────────────────────
  async function runScreener() {
    const r = await fetch(`${apiBase}/screen`)
    signals.value = await r.json()
  }

  // ── Data collection ───────────────────────────────────
  async function collectData() {
    const r = await fetch(`${apiBase}/data/collect`, { method: 'POST' })
    return await r.json()
  }

  // ── Watchlist management ─────────────────────────────
  async function postWatchlist(market: Market, codes: string[]): Promise<boolean> {
    // 先远端后本地（审计 B1）：POST 失败不得污染内存缓存 — 否则 UI 与服务端永久分叉
    try {
      const r = await fetch(`/api/watchlist/${market}?stocks=${codes.map(encodeURIComponent).join(',')}`, { method: 'POST' })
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

  let searchSeq = 0
  async function searchStocks(query: string) {
    if (!query || query.length < 1) { searchSeq++; searchResults.value = []; return }
    const seq = ++searchSeq
    try {
      const r = await fetch(`/api/search?q=${encodeURIComponent(query)}&limit=8`)
      if (!r.ok) throw new Error(`search ${r.status}`)
      const data = await r.json()
      if (seq === searchSeq) searchResults.value = (data.results || []) as any[]
    } catch { if (seq === searchSeq) searchResults.value = [] }
  }

  // ── Market switching ──────────────────────────────────
  function switchMarket(market: Market) {
    activeMarket.value = market
    quotes.value = []
    kline.value = []
    signals.value = []
    fetchQuotes(market)
  }

  return {
    quotes, kline, signals, loading, activeMarket, selectedCode, searchResults,
    loadWatchlist, fetchQuotes, fetchKLine, runScreener, collectData, switchMarket,
    addToWatchlist, removeFromWatchlist, searchStocks,
  }
})
