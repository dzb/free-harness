import { defineStore } from 'pinia'
import { ref } from 'vue'

const apiBase = '/api'
let eventSource: EventSource | null = null

export const useNotificationStore = defineStore('notification', () => {
  const notifications = ref<{ type: string; message: string; time: number }[]>([])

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
        else return
        notifications.value.unshift({ type: evt.type, message, time: Date.now() })
        if (notifications.value.length > 10) notifications.value.pop()
      } catch (_) {}
    }
    eventSource.onerror = () => {
      eventSource?.close()
      eventSource = null
      setTimeout(connectEvents, 10000)
    }
  }

  function disconnectEvents() {
    eventSource?.close()
    eventSource = null
  }

  return { notifications, connectEvents, disconnectEvents }
})
