import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useDiagnosisStore } from './diagnosis'

const okResponse = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

describe('diagnosis store', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.stubGlobal('fetch', vi.fn())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('mapResult 把实时结果归一为视图（fromHistory=false）', () => {
    const store = useDiagnosisStore()
    const view = store.mapResult({
      ticker: '600519',
      decision: 'BUY',
      analystReportsJson: '[]',
    })
    expect(view.ticker).toBe('600519')
    expect(view.decision).toBe('BUY')
    expect(view.fromHistory).toBe(false)
  })

  it('loadHistoryEntry 恢复历史条目并保留 orchestration（A2 语义）', () => {
    const store = useDiagnosisStore()
    store.loadHistoryEntry({
      code: '000001',
      name: '平安银行',
      orchestration: 'pm-loop',
      analystReports: '[]',
    })
    expect(store.diagnosis?.ticker).toBe('000001')
    expect(store.diagnosis?.tickerName).toBe('平安银行')
    expect(store.diagnosis?.orchestration).toBe('pm-loop')
    expect(store.diagnosis?.fromHistory).toBe(true)
  })

  it('loadHistoryEntry 对空条目 no-op', () => {
    const store = useDiagnosisStore()
    store.loadHistoryEntry(null)
    expect(store.diagnosis).toBeNull()
  })

  it('fetchDiagHistory 兼容数组与 {history} 两种响应', async () => {
    const store = useDiagnosisStore()

    vi.mocked(fetch).mockResolvedValue(okResponse([{ code: '600519' }]))
    await store.fetchDiagHistory('600519')
    expect(store.diagHistory).toEqual([{ code: '600519' }])

    vi.mocked(fetch).mockResolvedValue(okResponse({ history: [{ code: '000001' }] }))
    await store.fetchDiagHistory('000001')
    expect(store.diagHistory).toEqual([{ code: '000001' }])
  })

  it('fetchDiagHistory 的 style 查询参数：value 省略、其它追加', async () => {
    const store = useDiagnosisStore()
    vi.mocked(fetch).mockResolvedValue(okResponse([]))

    await store.fetchDiagHistory('600519', 'value')
    expect(fetch).toHaveBeenLastCalledWith('/api/analysis/600519/history?limit=15')

    await store.fetchDiagHistory('600519', 'momentum')
    expect(fetch).toHaveBeenLastCalledWith(
      '/api/analysis/600519/history?limit=15&style=momentum',
    )
  })

  it('fetchDiagHistory 失败时清空为 []', async () => {
    const store = useDiagnosisStore()
    store.diagHistory = [{ code: 'old' }]
    vi.mocked(fetch).mockRejectedValue(new Error('network'))
    await store.fetchDiagHistory('600519')
    expect(store.diagHistory).toEqual([])
  })

  it('cancelDiagnosis 复位 loading / progress / label', () => {
    const store = useDiagnosisStore()
    store.diagLoading = true
    store.diagProgress = 40
    store.diagLabel = '分析中'
    store.cancelDiagnosis()
    expect(store.diagLoading).toBe(false)
    expect(store.diagProgress).toBe(0)
    expect(store.diagLabel).toBe('')
  })
})
