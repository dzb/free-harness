import { defineStore } from 'pinia'
import { ref } from 'vue'

export type Market = 'CN' | 'US' | 'HK'

export const useMarketStore = defineStore('market', () => {
  const quotes = ref<any[]>([])
  const kline = ref<any[]>([])
  const signals = ref<any[]>([])
  const diagnosis = ref<any>(null)
  const diagLoading = ref(false)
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
  async function runDiagnosis(code: string) {
    diagLoading.value = true
    diagnosis.value = null
    try {
      const m = activeMarket.value
      let endpoint: string
      if (m === 'US') endpoint = `${apiBase}/us/diagnosis/${code}`
      else if (m === 'HK') endpoint = `${apiBase}/hk/diagnosis/${code}`
      else endpoint = `${apiBase}/diagnosis/${code}`
      const r = await fetch(endpoint)
      diagnosis.value = await r.json()
    } finally { diagLoading.value = false }
  }

  // ── Data collection ───────────────────────────────────
  async function collectData() {
    const r = await fetch(`${apiBase}/data/collect`, { method: 'POST' })
    return await r.json()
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
    quotes, kline, signals, diagnosis, diagLoading, loading, activeMarket,
    fetchQuotes, fetchKLine, runScreener, runDiagnosis, collectData, switchMarket,
    CN_WATCHLIST, US_WATCHLIST, HK_WATCHLIST, watchlistFor,
  }
})
