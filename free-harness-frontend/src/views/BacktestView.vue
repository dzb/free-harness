<template>
  <div class="page page-narrow">
  <NCard size="small">
    <template #header>
      <div class="card-hdr">
        <span style="font-weight:600">策略回测</span>
        <NSpace :size="6">
          <NSelect v-model:value="btStrategy" :options="btStrategyOptions" size="tiny" style="width:90px" />
          <NButton @click="runBacktest" size="tiny" type="primary" :loading="btLoading">运行</NButton>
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
    <div v-if="coverageNotice" class="bt-coverage">⚠ {{ coverageNotice }}</div>
    <div v-if="btLoading" style="padding:20px;text-align:center;color:var(--text-3)">回测计算中（约 1-2 分钟）...</div>
    <div v-if="btResult?.records?.length" style="margin-top:10px">
      <BacktestNavChart :records="btResult.records" :benchmark-code="btResult.config?.benchmarkCode" />
    </div>
    <div v-if="btResult?.records?.length" style="margin-top:8px">
      <NDataTable size="small" :columns="btPeriodColumns" :data="btPeriodData" :max-height="220" />
    </div>
  </NCard>
  </div>
</template>
<script setup lang="ts">
import { computed } from 'vue'
import { useBacktestRun, fmtPct } from '../composables/useBacktestRun'
import { useRouter } from 'vue-router'
import { useUiStore } from '../stores/ui'
import { NCard, NDataTable, NButton, NSpace, NSelect } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import BacktestNavChart from '../components/BacktestNavChart.vue'

// 回测触发状态机单源（轮次 2 去重：与 HomeView 共用 useBacktestRun）
const { btStrategy, btStrategyOptions, btLoading, btResult, runBacktest } = useBacktestRun()
const uiStore = useUiStore()
const router = useRouter()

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

/** 后端已把逐股因子缺口作为结果字段返回；只在 PARTIAL 时提示，避免正常回测噪声。 */
const coverageNotice = computed(() => {
  const fc = btResult.value?.factorCoverage
  if (!fc || fc.status !== 'PARTIAL') return ''
  const sample = fc.missingSample?.slice(0, 5).join('、')
  return `逐股因子覆盖不足：${fc.covered}/${fc.expected}` + (sample ? `；缺样 ${sample}` : '')
})

// fmtPct/runBacktest 单源 useBacktestRun（轮次 2）
</script>
<style scoped>
@import '../components/agent/agent.css';
</style>
<style scoped>
.card-hdr { display: flex; align-items: center; justify-content: space-between; width: 100%; }
.bt-metrics { display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 6px; }
.bt-metric { background: var(--surface-2); border-radius: 4px; padding: 6px 8px; display: flex; flex-direction: column; align-items: center; }
.bt-label { font-size: 11px; color: var(--text-3); }
.bt-val { font-size: 14px; font-weight: 700; }
.bt-val.up { color: var(--danger); }
.bt-val.down { color: var(--success); }
.bt-coverage { margin-top: 8px; padding: 6px 8px; border-radius: 4px; background: var(--warning-soft); color: var(--warning); font-size: 11px; line-height: 1.4; }
</style>
