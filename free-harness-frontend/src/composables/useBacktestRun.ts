import { computed, ref } from 'vue'
import type { DataTableColumns } from 'naive-ui'
import { errText } from '../utils/errors'

/** 回测逐日记录（BacktestResult.records[]，DailyRecord.toJson）。 */
export interface BacktestNavRow {
  date: string
  /** 组合净值（初始资金归一化到 1.0） */
  nav: number
  /** 基准净值（同为 1.0 起） */
  benchmarkNav: number
  cash: number
  positionValue: number
  positionCount: number
  fees?: number
  orders?: unknown[]
  positions?: unknown[]
}

/**
 * 回测汇总指标（BacktestMetrics.toJson）。后端 toJson 对每个键都无条件写入，
 * 所以这里全部为必填——视图里的 `metrics?.x >= 0` 比较也不会再"可能 undefined"。
 */
export interface BacktestMetrics {
  totalReturn: number
  annualizedReturn: number
  benchmarkReturn: number
  alpha: number
  betaAssumed: number
  sharpe: number
  sortino: number
  maxDrawdown: number
  calmar: number
  winRate: number
  tradeWinRate: number
  dailyWinRate: number
  fullExitWinRate: number
  activeReturn: number
  totalPeriods: number
  totalTrades: number
}

/** 逐股复权因子覆盖（BacktestResult.factorCoverage）。 */
export interface FactorCoverage {
  status: 'COMPLETE' | 'PARTIAL' | 'UNKNOWN'
  expected: number
  covered: number
  missingSample: string[]
  note?: string
}

/** /api/backtest/run 响应（BacktestResult.toJson）。 */
export interface BacktestResult {
  strategyId?: string
  config?: { benchmarkCode?: string }
  /** toJson 必定写入 metrics（即使为空记录也是零值指标）。 */
  metrics: BacktestMetrics
  factorCoverage?: FactorCoverage
  records?: BacktestNavRow[]
}

/** 百分比格式化（HomeView/BacktestView 曾逐字双份，连硬编码参数都一致）。 */
export function fmtPct(v: unknown) {
  if (v == null) return '-'
  // 数字直用；字符串/布尔按数值强制转换（与旧的算术隐式转换同值）
  const n = typeof v === 'number' ? v : Number(v)
  return (n >= 0 ? '+' : '') + (n * 100).toFixed(1) + '%'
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
  const btResult = ref<BacktestResult | null>(null)

  const btRecordColumns: DataTableColumns<BacktestNavRow> = [
    { title: '日期', key: 'date', width: 88 },
    { title: '组合净值', key: 'nav', width: 80, render: (r: BacktestNavRow) => r.nav?.toFixed?.(4) },
    { title: '基准净值', key: 'benchmarkNav', width: 80, render: (r: BacktestNavRow) => r.benchmarkNav?.toFixed?.(4) },
    { title: '持仓', key: 'positionCount', width: 56 },
    { title: '当日单', key: 'orders', width: 64, render: (r: BacktestNavRow) => r.orders?.length ?? 0 },
  ]
  const btRecordData = computed<BacktestNavRow[]>(() => (btResult.value?.records ?? []).slice().reverse())

  async function runBacktest() {
    btLoading.value = true
    btResult.value = null
    try {
      const r = await fetch(`/api/backtest/run?strategy=${btStrategy.value}&topN=30&start=2025-10-01`, { method: 'POST' })
      if (!r.ok) throw new Error('回测失败')
      btResult.value = await r.json()
    } catch (e) {
      alert('回测失败: ' + errText(e))
    } finally {
      btLoading.value = false
    }
  }

  return { btStrategy, btStrategyOptions, btLoading, btResult,
           btRecordColumns, btRecordData, runBacktest }
}
