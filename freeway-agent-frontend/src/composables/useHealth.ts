import { ref, onMounted } from 'vue'

interface HealthTopic {
  topic: string
  ok: boolean
}

export function useHealth() {
  const healthTopics = ref<HealthTopic[]>([])

  const fetchHealth = async () => {
    try {
      const resp = await fetch('/api/health')
      if (resp.ok) {
        const data = await resp.json()
        healthTopics.value = data.topics || []
      }
    } catch (error) {
      console.error('Failed to fetch health:', error)
    }
  }

  onMounted(() => {
    fetchHealth()

    // Refresh every 30s
    setInterval(fetchHealth, 30000)
  })

  return {
    healthTopics,
    fetchHealth
  }
}
