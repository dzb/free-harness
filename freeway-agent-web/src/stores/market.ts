import { defineStore } from 'pinia'
import { ref } from 'vue'

export const useMarketStore = defineStore('market', () => {
  const quotes = ref<any[]>([])
  const kline = ref<any[]>([])
  const signals = ref<any[]>([])
  const diagnosis = ref<any>(null)
  const diagLoading = ref(false)
  const loading = ref(false)
  const apiBase = 'http://localhost:8080/api'

  async function fetchBatch(codes: string[]) {
    loading.value = true
    try {
      const r = await fetch(`${apiBase}/quotes/batch?codes=${codes.join(',')}`)
      quotes.value = Object.values(await r.json())
    } finally { loading.value = false }
  }

  async function fetchKLine(code: string, days = 60) {
    const r = await fetch(`${apiBase}/quote/${code}/kline?days=${days}`)
    kline.value = await r.json()
  }

  async function runDiagnosis(code: string) {
    diagLoading.value = true
    diagnosis.value = null
    try {
      const r = await fetch(`${apiBase}/diagnosis/${code}`)
      diagnosis.value = await r.json()
    } finally { diagLoading.value = false }
  }

  async function runScreener() {
    const r = await fetch(`${apiBase}/screen`)
    signals.value = await r.json()
  }

  async function collectData() {
    const r = await fetch(`${apiBase}/data/collect`, { method: 'POST' })
    return await r.json()
  }

  return { quotes, kline, signals, diagnosis, diagLoading, loading,
    fetchBatch, fetchKLine, runDiagnosis, runScreener, collectData }
})
