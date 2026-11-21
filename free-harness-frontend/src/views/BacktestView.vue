<template>
  <NCard size="small">
    <template #header>
      <div class="card-hdr">
        <span style="font-weight:600">策略回测</span>
        <NSpace :size="6">
          <NSelect v-model:value="btStrategy" :options="btStrategyOptions" size="tiny" style="width:90px" />
          <NButton @click="runBacktest" size="tiny" type="primary" :loading="btLoading">运行</NButton>
          <NButton @click="exportBatchCsv" size="tiny" secondary :loading="csvLoading"
            :disabled="csvDisabled" :title="csvTip">导出 CSV</NButton>
          <NButton size="tiny" text @click="$router.push('/')">✕</NButton>
        </NSpace>
      </div>
    </template>
    <NButton size="small" secondary class="ask-agent" @click="askAgent">🤖 问 Agent 解读</NButton>
    <div v-if="btResult" class="bt-metrics">
      <div class="bt-metric"><span class="bt-label">总收益</span><span class="bt-val" :class="btResult.metrics?.totalReturn >= 0 ? 'up' : 'down'">{{ fmtPct(btResult.metrics?.totalReturn) }}</span></div>
      <div class="bt-metric"><span class="bt-label">基准</span><span class="bt-val">{{ fmtPct(btResult.metrics?.benchmarkReturn) }}</span></div>
      <div class="bt-metric"><span class="bt-label">年化</span><span class="bt-val">{{ fmtPct(btResult.metrics?.annualizedReturn) }}</span></div>
      <div class="bt-metric"><span class="bt-label">夏普</span><span class="bt-val">{{ btResult.metrics?.sharpe?.toFixed?.(2) }}</span></div>
      <div class="bt-metric"><span class="bt-label">回撤</span><span class="bt-val down">{{ fmtPct(btResult.metrics?.maxDrawdown) }}</span></div>
      <div class="bt-metric"><span class="bt-label">胜率</span><span class="bt-val">{{ fmtPct(btResult.metrics?.winRate) }}</span></div>
    </div>
    <div v-if="btLoading" style="padding:20px;text-align:center;color:#888">回测计算中（约 1-2 分钟）...</div>
    <div v-if="btResult?.records?.length" style="margin-top:10px">
      <BacktestNavChart :records="btResult.records" :benchmark-code="btResult.config?.benchmarkCode" />
    </div>
    <div v-if="btResult?.records?.length" style="margin-top:8px">
      <NDataTable size="small" :columns="btPeriodColumns" :data="btPeriodData" :max-height="220" />
    </div>
  </NCard>
</template>
<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useBacktestRun, fmtPct } from '../composables/useBacktestRun'
import { useRouter } from 'vue-router'
import { useUiStore } from '../stores/ui'
import { useMarketStore } from '../stores/market'
import { NCard, NDataTable, NButton, NSpace, NSelect, useMessage } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import BacktestNavChart from '../components/BacktestNavChart.vue'
import { apiGet } from '../api/client'

// 回测触发状态机单源（轮次 2 去重：与 HomeView 共用 useBacktestRun）
const { btStrategy, btStrategyOptions, btLoading, btResult, runBacktest } = useBacktestRun()
const uiStore = useUiStore()
const router = useRouter()
const marketStore = useMarketStore()
const message = useMessage()

// ── 批量回测 CSV 导出（GET /api/backtest/batch/{market}/csv → {csv, count}）──
// 后端返回的是 JSON 包裹的 CSV 文本，不是文件流，所以走 Blob + a[download]。
const csvLoading = ref(false)
/** 自选股是否非空：为空时没有可导出的批量回测数据（未知时不禁用，避免误挡）。 */
const hasWatchlist = ref(true)

onMounted(async () => {
  try {
    const codes = await marketStore.loadWatchlist('CN')
    hasWatchlist.value = codes.length > 0
  } catch { hasWatchlist.value = true }
})

const csvDisabled = computed(() => btLoading.value || !hasWatchlist.value)
const csvTip = computed(() => {
  if (btLoading.value) return '回测计算中，完成后再导出'
  if (!hasWatchlist.value) return '自选股为空，暂无可导出的批量回测数据'
  return '导出批量回测结果 CSV（最近一月 · 自选股）'
})

async function exportBatchCsv() {
  if (csvDisabled.value || csvLoading.value) return
  csvLoading.value = true
  try {
    const r = await apiGet<{ csv?: string; count?: number }>('/api/backtest/batch/CN/csv')
    const csv = r?.csv
    if (!csv || !(r?.count ?? 0)) {
      message.warning('暂无批量回测数据（自选股为空或最近一月无回测结果）')
      return
    }
    const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `batch-backtest-CN-${new Date().toISOString().slice(0, 10)}.csv`
    a.click()
    URL.revokeObjectURL(url)
    message.success(`已导出批量回测 CSV（自选股 ${r.count} 只）`)
  } catch (e: any) {
    message.error(`导出 CSV 失败：${e?.message ? String(e.message) : String(e)}`)
  } finally {
    csvLoading.value = false
  }
}

/** F3：把当前回测状态作为上下文带进对话（frontend-agent-design §3） */
function askAgent() {
  const m = btResult.value?.metrics
  const ctx = m
    ? `我刚跑完一轮回测（策略 ${btStrategy.value}，2025-10-01 起）：总收益 ${fmtPct(m.totalReturn)}、夏普 ${m.sharpe?.toFixed?.(2) ?? '?'}、回撤 ${fmtPct(m.maxDrawdown)}。帮我解读这份结果：有什么风险点？下一步该看什么数据？`
    : `帮我分析一下 ${btStrategy.value} 策略现在适不适合回测，需要什么数据？`
  uiStore.setChatDraft(ctx)
  router.push('/chat')
}

const btPeriodColumns: DataTableColumns = [
  { title: '日期', key: 'date', width: 96 },
  { title: '组合净值', key: 'nav', width: 84, render: (r: any) => r.nav?.toFixed?.(4) },
  { title: '基准净值', key: 'benchmarkNav', width: 84, render: (r: any) => r.benchmarkNav?.toFixed?.(4) },
  {
    title: '仓位%', key: 'weight', width: 72,
    render: (r: any) => r.nav > 0 ? ((r.positionValue / r.nav) * 100).toFixed(1) + '%' : '-',
  },
  { title: '现金%', key: 'cash', width: 72, render: (r: any) => r.nav > 0 ? ((r.cash / r.nav) * 100).toFixed(1) + '%' : '-' },
  { title: '持仓数', key: 'positionCount', width: 64 },
]
const btPeriodData = computed(() => btResult.value?.records?.slice() ?? [])

// fmtPct/runBacktest 单源 useBacktestRun（轮次 2）
</script>
<style scoped>
@import '../components/agent/agent.css';
</style>
<style scoped>
.card-hdr { display: flex; align-items: center; justify-content: space-between; width: 100%; }
.bt-metrics { display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 6px; }
.bt-metric { background: #1a1a2e; border-radius: 4px; padding: 6px 8px; display: flex; flex-direction: column; align-items: center; }
.bt-label { font-size: 11px; color: #888; }
.bt-val { font-size: 14px; font-weight: 700; }
.bt-val.up { color: #d03050; }
.bt-val.down { color: #18a058; }
</style>
