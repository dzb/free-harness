import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useMarketStore } from './market'

const ok = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

describe('market store screener', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.stubGlobal('fetch', vi.fn())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('runScreener reads the /api/screen stocks envelope', async () => {
    vi.mocked(fetch).mockResolvedValue(ok({
      criteria: 'maGoldenCross',
      matched: 1,
      stocks: [{ code: '600519', signal: 'maGoldenCross', reason: 'MA5 上穿 MA20', score: 82 }],
    }))
    const store = useMarketStore()
    await store.runScreener()
    expect(store.signals).toEqual([
      { code: '600519', signal: 'maGoldenCross', reason: 'MA5 上穿 MA20', score: 82 },
    ])
  })

  it('runScreener clears old signals when the endpoint fails', async () => {
    vi.mocked(fetch).mockResolvedValue({ ok: false, status: 503 } as Response)
    const store = useMarketStore()
    await store.runScreener()
    expect(store.signals).toEqual([])
  })
})
