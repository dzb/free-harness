import { computed, h, ref } from 'vue'
import { NTag } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import { errText } from '../utils/errors'

/** 单只荐股（/api/batch/recommendations 的 overall[] 与 strategies[].picks[]）。 */
export interface BatchRow {
  code: string
  name?: string
  industry?: string
  strategy?: string
  score?: number
  /** BUY / OVERWEIGHT / HOLD / UNDERWEIGHT / SELL */
  signal?: string
  reason?: string
  rank?: number
  techScore?: number
  fundamentalScore?: number
}

/** 单策略荐股组。 */
export interface BatchStrategyPicks { strategy: string; picks: BatchRow[] }

/** 批量荐股响应（RecommendationService.DailyRecommendation.toJson()）。 */
export interface BatchResult {
  date?: string
  status?: string
  overall?: BatchRow[]
  strategies?: BatchStrategyPicks[]
  /** 旧版响应字段（已不再下发），视图侧保留兜底读取。 */
  summary?: unknown
}

/** /api/batch/status 的运行摘要。 */
export interface BatchSummary {
  date?: string
  status?: string
  totalScored?: number
  topCount?: number
  topScores?: unknown[]
  strategyCounts?: Record<string, number>
  running?: boolean
}

/** 批量视图的策略切换项（all = 综合榜）。 */
export type BatchStrategy = 'all' | 'value' | 'momentum' | 'garp'

/** 表格行（开启 withIndex 时多一列序号）。 */
type DecoratedBatchRow = BatchRow & { _idx?: number }

/**
 * 批量评分状态机单源（轮次 2 重复治理：HomeView/BatchView 曾整段复制）。
 * 视图解构后绑定不变。
 */
export function useBatchRun(opts: { withIndex?: boolean } = {}) {
  const batchLoading = ref(false)
  const batchResult = ref<BatchResult | null>(null)
  const batchStrategy = ref<BatchStrategy>('all')
  const batchSummary = ref<BatchSummary | null>(null)
  const batchDate = ref('')

  const batchColumns: DataTableColumns<BatchRow> = [
    { title: '#', key: 'seq', width: 36, render: (_: BatchRow, i: number) => i + 1 },
    { title: '代码', key: 'code', width: 72 },
    { title: '名称', key: 'name', width: 84, ellipsis: { tooltip: true } },
    { title: '综合分', key: 'score', width: 68, render: (r: BatchRow) => h('span', {
      style: {
        color: (r.score ?? 0) >= 70 ? '#d03050' : (r.score ?? 0) >= 60 ? '#f0a020' : '#999',
        fontWeight: '500',
      }
    }, r.score?.toFixed?.(1) ?? '-') },
    { title: '信号', key: 'signal', width: 66, render: (r: BatchRow) => h(NTag, {
      size: 'tiny', type: r.signal === 'BUY' ? 'success' : r.signal === 'SELL' ? 'error' : 'warning',
      bordered: false
    }, () => r.signal) },
    { title: '技术', key: 'techScore', width: 44, render: (r: BatchRow) => r.techScore?.toFixed?.(0) ?? '-' },
    { title: '基本面', key: 'fundamentalScore', width: 56, render: (r: BatchRow) => r.fundamentalScore?.toFixed?.(0) ?? '-' },
    { title: '推荐理由', key: 'reason', ellipsis: { tooltip: true } },
  ]

  const decorate = (s: BatchRow, i: number): DecoratedBatchRow =>
    opts.withIndex ? { ...s, _idx: i + 1 } : { ...s }

  const batchDisplay = computed<DecoratedBatchRow[]>(() => {
    if (!batchResult.value) return []
    if (batchStrategy.value === 'all') {
      return (batchResult.value.overall || []).map(decorate)
    }
    const pick = batchResult.value.strategies?.find((s) => s.strategy === batchStrategy.value)
    return (pick?.picks || []).map(decorate)
  })

  function switchBatchStrategy(v: BatchStrategy) { batchStrategy.value = v }

  async function runBatch() {
    if (batchLoading.value) return
    batchLoading.value = true
    batchResult.value = null
    try {
      const runResp = await fetch('/api/batch/run', { method: 'POST' })
      if (!runResp.ok) throw new Error(`batch run ${runResp.status}`)
      const r = await fetch('/api/batch/recommendations')
      if (!r.ok) throw new Error('评分失败')
      const data = await r.json()
      batchResult.value = data
      batchDate.value = data.date || new Date().toLocaleDateString('zh-CN')
      batchStrategy.value = 'all'
      const s = await fetch('/api/batch/status')
      if (s.ok) batchSummary.value = await s.json()
    } catch (e) {
      alert('批量评分失败: ' + errText(e))
    } finally {
      batchLoading.value = false
    }
  }

  return { batchLoading, batchResult, batchStrategy, batchSummary, batchDate,
           batchColumns, batchDisplay, switchBatchStrategy, runBatch }
}
