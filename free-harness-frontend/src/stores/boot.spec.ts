import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { overallPercent, useBootStore } from './boot'

const ok = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

describe('boot store', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.stubGlobal('fetch', vi.fn())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('fetchStatus 解析状态并暴露 ready / activeWatchlist', async () => {
    vi.mocked(fetch).mockResolvedValue(ok({
      stage: 'pending',
      ready: false,
      llm: { configured: false },
      watchlist: [
        { code: '600519', name: '贵州茅台', klineReady: false, fundamentalsReady: false, skipped: false },
        { code: '000333', name: '美的集团', klineReady: false, fundamentalsReady: false, skipped: true },
      ],
      phases: {},
    }))
    const store = useBootStore()
    await store.fetchStatus()

    expect(store.status?.stage).toBe('pending')
    expect(store.ready).toBe(false)
    expect(store.activeWatchlist.map((w) => w.code)).toEqual(['600519'])
  })

  it('start POST codes 并更新为 collecting', async () => {
    vi.mocked(fetch).mockResolvedValue(ok({
      stage: 'collecting',
      ready: false,
      llm: { configured: true },
      watchlist: [],
      phases: {},
    }))
    const store = useBootStore()
    await store.start(['600519'], 1)
    store.stopPolling()

    expect(fetch).toHaveBeenCalledWith('/api/boot/start', expect.objectContaining({
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
    }))
    const init = vi.mocked(fetch).mock.calls[0][1] as RequestInit
    expect(JSON.parse(init.body as string)).toEqual({ codes: ['600519'], sinceYears: 1 })
    expect(store.status?.stage).toBe('collecting')
  })

  it('skipStock POST 到编码后的路径', async () => {
    vi.mocked(fetch).mockResolvedValue(ok({
      stage: 'collecting',
      ready: false,
      llm: { configured: true },
      watchlist: [],
      skipped: ['600519'],
      phases: {},
    }))
    const store = useBootStore()
    await store.skipStock('600519')
    expect(fetch).toHaveBeenCalledWith('/api/boot/skip-stock/600519', { method: 'POST' })
    expect(store.status?.skipped).toEqual(['600519'])
  })

  it('saveLlmKey POST 并刷新为已配置', async () => {
    let configured = false
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      if (url === '/api/setup/llm' && init?.method === 'POST') {
        configured = true
        return ok({ applied: true })
      }
      if (url === '/api/boot/status') {
        return ok({ stage: 'pending', ready: false, llm: { configured }, watchlist: [], phases: {} })
      }
      return ok({})
    })
    const store = useBootStore()
    const result = await store.saveLlmKey('sk-1234567890', 'https://gw.example/v1')

    expect(result).toMatchObject({ applied: true })
    expect(store.status?.llm.configured).toBe(true)
    expect(fetch).toHaveBeenCalledWith('/api/setup/llm', expect.objectContaining({
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
    }))
  })

  it('overallPercent 汇总嵌套 phases 明细（后端 compactPhases 形状）', () => {
    expect(overallPercent(undefined)).toBe(0)
    expect(overallPercent({})).toBe(0)
    expect(overallPercent({
      phases: {
        kline_daily: { status: 'done', completed: 10, total: 10 },
        fundamentals: { status: 'running', completed: 5, total: 10 },
        news: { status: 'pending', completed: 0, total: 0 },
      },
    })).toBe(75)
    // 超量也钳制在 100
    expect(overallPercent({ phases: { p: { completed: 30, total: 10 } } })).toBe(100)
  })

  it('后端失败时保留 error 且不崩溃', async () => {
    vi.mocked(fetch).mockRejectedValue(new Error('backend down'))
    const store = useBootStore()
    const result = await store.fetchStatus()
    expect(result).toBeNull()
    expect(store.error).toContain('backend down')
  })
})
