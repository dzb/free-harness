<template>
  <div class="sector-panel">
    <div class="sp-header">
      <span class="sp-title">板块加速度</span>
      <NSelect v-model:value="days" :options="dayOptions" size="tiny" style="width:70px" @update:value="fetchData" />
      <NButton text size="tiny" @click="fetchData" :loading="loading">刷新</NButton>
    </div>
    <div v-if="loading" style="text-align:center;padding:20px;color:#888">加载中...</div>
    <div v-else-if="!entries.length" style="text-align:center;padding:20px;color:#666">
      暂无板块数据<br><span style="font-size:12px;color:#999">（需先采集板块快照，每日 15:30 自动运行）</span>
    </div>
    <div v-else class="sp-table-wrap">
      <table class="sp-table">
        <thead>
          <tr>
            <th style="width:30px">#</th>
            <th>板块</th>
            <th style="width:50px">热度</th>
            <th style="width:60px">Δ变化</th>
            <th style="width:45px">连续</th>
            <th style="width:65px">趋势</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(e, i) in entries" :key="e.name" :class="rowClass(e)">
            <td class="tc-muted">{{ i + 1 }}</td>
            <td class="sp-name">{{ e.name }}</td>
            <td class="tc-num">{{ e.heat }}</td>
            <td :class="deltaClass(e)">{{ e.delta > 0 ? '+' : '' }}{{ e.delta }}</td>
            <td class="tc-muted">{{ e.consecutiveDays }}天</td>
            <td :style="{ color: trendColor(e.trend), fontWeight: 600 }">{{ e.trend }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { NSelect, NButton } from 'naive-ui'

interface AccelEntry {
  name: string
  heat: number
  delta: number
  trend: string
  avgChange: number
  consecutiveDays: number
}

const entries = ref<AccelEntry[]>([])
const loading = ref(false)
const days = ref(5)
const dayOptions = [
  { label: '3天', value: 3 }, { label: '5天', value: 5 },
  { label: '7天', value: 7 }, { label: '14天', value: 14 }
]

onMounted(() => fetchData())

async function fetchData() {
  loading.value = true
  try {
    const r = await fetch(`/api/sectors/acceleration?days=${days.value}&topN=30`)
    const j = await r.json()
    entries.value = j.entries || []
  } catch (e) { /* noop */ }
  finally { loading.value = false }
}

function rowClass(e: AccelEntry) {
  if (e.delta >= 10) return 'row-hot'
  if (e.delta <= -10) return 'row-cold'
  return ''
}

function deltaClass(e: AccelEntry) {
  return e.delta > 0 ? 'tc-up' : e.delta < 0 ? 'tc-down' : 'tc-muted'
}

function trendColor(t: string) {
  if (t.includes('流入') || t.includes('活跃')) return '#ef5350'
  if (t.includes('退潮') || t.includes('减速')) return '#26a69a'
  return '#888'
}
</script>

<style scoped>
.sector-panel { background: var(--bg-card, #1e1e2e); border-radius: 8px; padding: 12px; }
.sp-header { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; }
.sp-title { font-weight: 600; font-size: 14px; }
.sp-table-wrap { max-height: 420px; overflow-y: auto; }
.sp-table { width: 100%; border-collapse: collapse; font-size: 12px; }
.sp-table th { position: sticky; top: 0; background: var(--bg-card, #1e1e2e); text-align: left; color: #888; font-weight: 500; padding: 4px 6px; border-bottom: 1px solid #333; z-index: 1; }
.sp-table td { padding: 3px 6px; border-bottom: 1px solid #2a2a3a; }
.sp-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 120px; }
.tc-num { text-align: right; }
.tc-muted { text-align: center; color: #888; }
.tc-up { text-align: center; color: #ef5350; font-weight: 600; }
.tc-down { text-align: center; color: #26a69a; font-weight: 600; }
.row-hot { background: rgba(239,83,80,0.06); }
.row-cold { background: rgba(38,166,154,0.06); }
</style>
