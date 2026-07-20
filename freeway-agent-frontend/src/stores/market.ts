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

  // ── Data collection ───────────────────────────────────
  async function collectData() {
    const r = await fetch(`${apiBase}/data/collect`, { method: 'POST' })
    return await r.json()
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
