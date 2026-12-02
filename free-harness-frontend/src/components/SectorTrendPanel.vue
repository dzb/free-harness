<template>
  <div class="sector-panel">
    <div class="sp-header">
      <span class="sp-title">板块趋势（近 {{ days }} 日）</span>
      <NSelect v-model:value="days" :options="dayOptions" size="tiny" style="width:70px" @update:value="fetchData" />
      <NButton text size="tiny" @click="fetchData" :loading="loading">刷新</NButton>
    </div>
    <div v-if="loading" style="text-align:center;padding:20px;color:var(--text-3)">加载中...</div>
    <div v-else-if="!hottest.length" style="text-align:center;padding:20px;color:var(--text-3)">
      暂无板块趋势数据<br><span style="font-size:12px;color:var(--text-3)">（需先采集板块快照，每日 15:30 自动运行）</span>
    </div>
    <div v-else class="sp-table-wrap">
      <table class="sp-table">
        <thead>
          <tr>
            <th style="width:30px">#</th>
            <th>板块</th>
            <th style="width:50px">热度</th>
            <th style="width:70px">出现天数</th>
            <th style="width:75px">平均涨幅</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(h, i) in hottest" :key="h.name">
            <td class="tc-muted">{{ i + 1 }}</td>
            <td class="sp-name">{{ h.name }}</td>
            <td class="tc-num">{{ h.heat }}</td>
            <td class="tc-muted">{{ h.appearanceDays }}天</td>
            <td :class="changeClass(h.avgChangePct)">{{ fmtPct(h.avgChangePct) }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { NSelect, NButton, useMessage } from 'naive-ui'
import { apiGet } from '../api/client'

/** 单日板块快照（`GET /api/sectors/trend` 的 days[] 元素）。 */
interface TrendSector {
  name: string
  changePct: number
  stockCount: number
  leader: string
}

interface TrendDay {
  date: string
  sectors: TrendSector[]
}

/** 窗口内热度榜条目。 */
interface HottestSector {
  name: string
  heat: number
  appearanceDays: number
  avgChangePct: number
}

interface SectorTrendResponse {
  source: string
  type: string
  days: TrendDay[]
  hottest: HottestSector[]
}

// 上游 industry 接口在本机被封（连接重置），只做 concept，避免暴露必失败路径
const TREND_QUERY = 'type=concept&source=eastmoney&topN=10'

const hottest = ref<HottestSector[]>([])
const loading = ref(false)
const days = ref(30)
const message = useMessage()
const dayOptions = [
  { label: '7天', value: 7 }, { label: '14天', value: 14 }, { label: '30天', value: 30 },
]

onMounted(() => fetchData())

async function fetchData() {
  loading.value = true
  try {
    const r = await apiGet<SectorTrendResponse>(`/api/sectors/trend?days=${days.value}&${TREND_QUERY}`)
    // 后端已按 heat 降序；这里再排一次，契约变化时不至于表格顺序失真
    hottest.value = [...(r.hottest ?? [])].sort((a, b) => b.heat - a.heat)
  } catch (e) {
    hottest.value = []
    message.error(`板块趋势加载失败：${e instanceof Error ? e.message : String(e)}`)
  } finally {
    loading.value = false
  }
}

// 项目约定：红涨绿跌（与 SectorPanel 一致）
function changeClass(v: number) {
  return v > 0 ? 'tc-up' : v < 0 ? 'tc-down' : 'tc-muted'
}

function fmtPct(v: number) {
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}
</script>

<style scoped>
.sector-panel { background: var(--surface); border: 1px solid var(--border); border-radius: 12px; padding: 14px 16px; }
.sp-header { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; }
.sp-title { font-weight: 600; font-size: 14px; }
/* 滚动统一交给右面板（与 SectorPanel 一致：卡片内部不再定高滚动） */
.sp-table { width: 100%; border-collapse: collapse; font-size: 12px; }
.sp-table th { position: sticky; top: 0; background: var(--surface); text-align: left; color: var(--text-3); font-weight: 500; padding: 6px; border-bottom: 1px solid var(--border); z-index: 1; }
.sp-table td { padding: 5px 6px; border-bottom: 1px solid var(--border); color: var(--text-2); }
.sp-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 120px; }
.tc-num { text-align: right; }
.tc-muted { text-align: center; color: var(--text-3); }
.tc-up { text-align: center; color: var(--danger); font-weight: 600; }
.tc-down { text-align: center; color: var(--success); font-weight: 600; }
</style>
