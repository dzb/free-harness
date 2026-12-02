import { defineStore } from 'pinia'
import { computed, ref } from 'vue'

/** 首启引导状态（docs/first-run.md §9）。后端 /api/boot/* 的单一镜像。 */

const API = '/api/boot'

export interface BootCodeStatus {
  code: string
  name: string
  klineReady: boolean
  fundamentalsReady: boolean
  skipped: boolean
}

/** 单阶段回填进度（后端 compactPhases：无 doneCodes/errors 明细）。 */
export interface BootPhaseProgress {
  status?: string
  completed?: number
  total?: number
  errorCount?: number
}

/** 回填整体进度：后端 BackfillProgress.toJson 的外层 + phases 明细。 */
export interface BootProgress {
  status?: string
  startedAt?: string
  completedAt?: string
  phases?: Record<string, BootPhaseProgress>
}

/** 总进度百分比：取 phases 明细里的 completed/total 汇总（0–100）。 */
export function overallPercent(progress?: BootProgress | null): number {
  const phases = progress?.phases || {}
  let done = 0
  let total = 0
  for (const p of Object.values(phases)) {
    if ((p.total || 0) > 0) {
      done += p.completed || 0
      total += p.total || 0
    }
  }
  return total > 0 ? Math.min(100, Math.round((done / total) * 100)) : 0
}

export interface BootStatus {
  stage: string
  ready: boolean
  mode: string
  sinceDate: string
  startedAt?: string | null
  completedAt?: string | null
  error?: string
  llm: { configured: boolean }
  indexCount: number
  benchmarkReady: boolean
  watchlist: BootCodeStatus[]
  skipped: string[]
  running?: boolean
  phases?: BootProgress
  background?: { stage: string; sinceDate?: string; completedAt?: string; error?: string }
}

export const useBootStore = defineStore('boot', () => {
  const status = ref<BootStatus | null>(null)
  const loading = ref(false)
  const error = ref('')
  let timer: ReturnType<typeof setInterval> | null = null

  const ready = computed(() => status.value?.ready === true)
  const collecting = computed(() => status.value?.stage === 'collecting')
  const activeWatchlist = computed(() =>
    (status.value?.watchlist || []).filter((w) => !w.skipped))

  async function fetchStatus(): Promise<BootStatus | null> {
    try {
      const r = await fetch(`${API}/status`)
      if (!r.ok) throw new Error(`HTTP ${r.status}`)
      status.value = await r.json()
      error.value = ''
      return status.value
    } catch (e) {
      error.value = e instanceof Error ? e.message : String(e)
      return null
    } finally {
      loading.value = false
    }
  }

  async function start(codes?: string[], sinceYears?: number): Promise<BootStatus> {
    const r = await fetch(`${API}/start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ codes, sinceYears }),
    })
    if (!r.ok) {
      const body = await r.json().catch(() => ({}))
      throw new Error(body.error || `HTTP ${r.status}`)
    }
    const next: BootStatus = await r.json()
    status.value = next
    ensurePolling()
    return next
  }

  /**
   * 跳过准备页：延迟 N 秒后仍未就绪则自动快速采集（P2-A）。
   * 期间手动 start() 会让后端的 defer 作废。
   */
  async function defer(): Promise<BootStatus | null> {
    try {
      const r = await fetch(`${API}/defer`, { method: 'POST' })
      if (!r.ok) return null
      const next = await r.json()
      // 只认真正的状态体，别让异常响应把 status 冲掉
      if (!next || typeof next !== 'object' || !('stage' in next)) return null
      status.value = next as BootStatus
      return status.value
    } catch {
      return null   // 离开页面时不因网络抖动挡路
    }
  }

  /** 保存 LLM 密钥（后端热生效并落盘）；成功后刷新 boot 状态。 */
  async function saveLlmKey(apiKey: string, baseUrl?: string,
                            extra?: Record<string, unknown>): Promise<Record<string, unknown>> {
    const r = await fetch('/api/setup/llm', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        apiKey: apiKey?.trim() || undefined,
        baseUrl: baseUrl?.trim() || undefined,
        ...extra,
      }),
    })
    if (!r.ok) {
      const body = await r.json().catch(() => ({}))
      throw new Error(body.error || `HTTP ${r.status}`)
    }
    const result = await r.json()
    await fetchStatus()
    return result
  }

  async function skipStock(code: string): Promise<BootStatus> {
    const r = await fetch(`${API}/skip-stock/${encodeURIComponent(code)}`, { method: 'POST' })
    if (!r.ok) {
      const body = await r.json().catch(() => ({}))
      throw new Error(body.error || `HTTP ${r.status}`)
    }
    const next: BootStatus = await r.json()
    status.value = next
    return next
  }

  /** 采集/后台任务在跑时轮询（2.5s），空闲自动停。 */
  function ensurePolling() {
    if (timer) return
    timer = setInterval(async () => {
      await fetchStatus()
      const st = status.value
      const busy = !!st && (st.stage === 'collecting'
        || st.background?.stage === 'running'
        || st.background?.stage === 'scheduled')
      if (!busy) stopPolling()
    }, 2500)
  }

  function stopPolling() {
    if (timer) {
      clearInterval(timer)
      timer = null
    }
  }

  return {
    status, loading, error, ready, collecting, activeWatchlist,
    fetchStatus, start, defer, skipStock, saveLlmKey, ensurePolling, stopPolling,
  }
})
