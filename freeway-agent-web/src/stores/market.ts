import { defineStore } from 'pinia'
import { ref } from 'vue'

interface StockQuote {
  code: string; name: string; curPrice: number; lastClose: number;
  open: number; high: number; low: number; volume: number;
  peTTM: number; pb: number; totalValue: number; changePct: number;
}

interface KLineBar {
  date: string; open: number; high: number; low: number; close: number; volume: number;
}

interface ScoringSignal {
  code: string; screenerName: string; score: number; reason: string; signalDate: string;
}

export const useMarketStore = defineStore('market', () => {
  const quotes = ref<StockQuote[]>([])
  const kline = ref<KLineBar[]>([])
  const signals = ref<ScoringSignal[]>([])
  const loading = ref(false)
  const apiBase = 'http://localhost:8080/api'

  async function fetchBatch(codes: string[]) {
    loading.value = true
    try {
      const r = await fetch(`${apiBase}/quotes/batch?codes=${codes.join(',')}`)
      const data = await r.json()
      quotes.value = Object.values(data) as StockQuote[]
    } finally { loading.value = false }
  }

  async function fetchKLine(code: string, days = 60) {
    const r = await fetch(`${apiBase}/quote/${code}/kline?days=${days}`)
    kline.value = await r.json()
  }

  async function runScreener() {
    const r = await fetch(`${apiBase}/screen`)
    signals.value = await r.json()
  }

  async function collectData() {
    const r = await fetch(`${apiBase}/data/collect`, { method: 'POST' })
    return await r.json()
  }

  return { quotes, kline, signals, loading, fetchBatch, fetchKLine, runScreener, collectData }
})
