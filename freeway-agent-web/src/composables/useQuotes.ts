import { ref, computed, onMounted } from 'vue'
import { useMarketStore } from '../stores/market'

export function useQuotes() {
  const store = useMarketStore()

  const refresh = async () => {
    await store.fetchQuotes()
  }

  const collect = async () => {
    try {
      const resp = await fetch('/api/collect', { method: 'POST' })
      if (resp.ok) {
        console.log('Collection started')
      }
    } catch (error) {
      console.error('Collection failed:', error)
    }
  }

  onMounted(() => {
    refresh()
  })

  return {
    refresh,
    collect,

    // Store state
    quotes: computed(() => store.quotes),
    loading: computed(() => store.loading)
  }
}
