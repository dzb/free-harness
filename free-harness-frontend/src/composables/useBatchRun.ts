import { computed, ref } from 'vue'
import { NTag } from 'naive-ui'
import { h } from 'vue'
import type { DataTableColumns } from 'naive-ui'

/**
 * 批量评分状态机单源（轮次 2 重复治理：HomeView/BatchView 曾整段复制）。
 * 视图解构后绑定不变。
 */
export function useBatchRun(opts: { withIndex?: boolean } = {}) {
  const batchLoading = ref(false)
  const batchResult = ref<any>(null)
  const batchStrategy = ref('all')
  const batchSummary = ref<any>(null)
  const batchDate = ref('')

  const batchColumns: DataTableColumns = [
    { title: '#', key: 'seq', width: 36, render: (_: any, i: number) => i + 1 },
    { title: '代码', key: 'code', width: 72 },
    { title: '名称', key: 'name', width: 84, ellipsis: { tooltip: true } },
    { title: '综合分', key: 'score', width: 68, render: (r: any) => h('span', {
      style: { color: r.score >= 70 ? '#d03050' : r.score >= 60 ? '#f0a020' : '#999', fontWeight: '500' }
    }, r.score?.toFixed?.(1) ?? '-') },
    { title: '信号', key: 'signal', width: 66, render: (r: any) => h(NTag, {
      size: 'tiny', type: r.signal === 'BUY' ? 'success' : r.signal === 'SELL' ? 'error' : 'warning',
      bordered: false
    }, () => r.signal) },
    { title: '技术', key: 'techScore', width: 44, render: (r: any) => r.techScore?.toFixed?.(0) ?? '-' },
    { title: '基本面', key: 'fundamentalScore', width: 56, render: (r: any) => r.fundamentalScore?.toFixed?.(0) ?? '-' },
    { title: '推荐理由', key: 'reason', ellipsis: { tooltip: true } },
  ]

  const batchDisplay = computed(() => {
    if (!batchResult.value) return []
    const decorate = (s: any, i: number) =>
      opts.withIndex ? { ...s, _idx: i + 1 } : { ...s }
    if (batchStrategy.value === 'all') {
      return (batchResult.value.overall || []).map(decorate)
    }
    const pick = batchResult.value.strategies?.find((s: any) => s.strategy === batchStrategy.value)
    return (pick?.picks || []).map(decorate)
  })

  function switchBatchStrategy(v: string) { batchStrategy.value = v }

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
    } catch (e: any) {
      alert('批量评分失败: ' + e.message)
    } finally {
      batchLoading.value = false
    }
  }

  return { batchLoading, batchResult, batchStrategy, batchSummary, batchDate,
           batchColumns, batchDisplay, switchBatchStrategy, runBatch }
}
