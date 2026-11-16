import { computed, ref } from 'vue'
import type { DataTableColumns } from 'naive-ui'

/** 百分比格式化（HomeView/BacktestView 曾逐字双份，连硬编码参数都一致）。 */
export function fmtPct(v: any) {
  if (v == null) return '-'
  return (v >= 0 ? '+' : '') + (v * 100).toFixed(1) + '%'
}

/**
 * 回测触发状态机单源（轮次 2 重复治理）。
 * 对齐 BacktestResult.toJson(): records[]{date,nav,benchmarkNav,positionCount,orders}。
 */
export function useBacktestRun() {
  const btStrategy = ref('momentum')
  const btStrategyOptions = [
    { label: '价值型', value: 'value' }, { label: '动量型', value: 'momentum' }, { label: 'GARP', value: 'garp' }
  ]
  const btLoading = ref(false)
  const btResult = ref<any>(null)

  const btRecordColumns: DataTableColumns = [
    { title: '日期', key: 'date', width: 88 },
    { title: '组合净值', key: 'nav', width: 80, render: (r: any) => r.nav?.toFixed?.(4) },
    { title: '基准净值', key: 'benchmarkNav', width: 80, render: (r: any) => r.benchmarkNav?.toFixed?.(4) },
    { title: '持仓', key: 'positionCount', width: 56 },
    { title: '当日单', key: 'orders', width: 64, render: (r: any) => r.orders?.length ?? 0 },
  ]
  const btRecordData = computed(() => (btResult.value?.records ?? []).slice().reverse())

  async function runBacktest() {
    btLoading.value = true
    btResult.value = null
    try {
      const r = await fetch(`/api/backtest/run?strategy=${btStrategy.value}&topN=30&start=2025-10-01`, { method: 'POST' })
      if (!r.ok) throw new Error('回测失败')
      btResult.value = await r.json()
    } catch (e: any) {
      alert('回测失败: ' + e.message)
    } finally {
      btLoading.value = false
    }
  }

  return { btStrategy, btStrategyOptions, btLoading, btResult,
           btRecordColumns, btRecordData, runBacktest }
}
