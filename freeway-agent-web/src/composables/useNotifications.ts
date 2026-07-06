import { ref, onMounted, onUnmounted } from 'vue'

interface Notification {
  type: string
  message: string
  timestamp: number
}

export function useNotifications() {
  const notifications = ref<Notification[]>([])

  const addNotification = (type: string, message: string) => {
    notifications.value.push({
      type,
      message,
      timestamp: Date.now()
    })

    // Auto remove after 5 seconds
    setTimeout(() => {
      notifications.value.shift()
    }, 5000)
  }

  const setupEventSource = () => {
    const es = new EventSource('/api/events/stream')

    es.addEventListener('connected', () => {
      console.log('SSE connected')
    })

    es.addEventListener('message', (e) => {
      try {
        const evt = JSON.parse(e.data)
        if (evt.type !== 'heartbeat' && evt.type !== 'connected') {
          addNotification(evt.type, evt.message || JSON.stringify(evt))
        }
      } catch (err) {
        console.error('Failed to parse SSE event:', err)
      }
    })

    es.onerror = () => {
      console.error('SSE connection error')
      es.close()

      // Reconnect after 5s
      setTimeout(setupEventSource, 5000)
    }

    return es
  }

  let eventSource: EventSource | null = null

  onMounted(() => {
    eventSource = setupEventSource()
  })

  onUnmounted(() => {
    if (eventSource) {
      eventSource.close()
    }
  })

  return {
    notifications,
    addNotification
  }
}
