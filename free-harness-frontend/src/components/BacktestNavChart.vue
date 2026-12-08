<template>
  <div>
    <div class="nav-legend">
      <span class="lg"><i class="sw" :style="{ background: PORT_COLOR }"></i>组合净值</span>
      <span class="lg"><i class="sw" :style="{ background: BENCH_COLOR() }"></i>基准净值</span>
      <span class="lg muted">基准：{{ benchmarkName }}</span>
    </div>
    <div ref="c" style="width:100%;height:320px"></div>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, onUnmounted, watch, computed } from 'vue'
import { createChart, ColorType, LineSeries, type IChartApi, type ISeriesApi } from 'lightweight-charts'
import { useUiStore } from '../stores/ui'

// 颜色约定（A 股）：组合=红（涨/持有正收益），基准=蓝灰；背景/网格随主题
const PORT_COLOR = '#ef5350'
const BENCH_COLOR = () => ui.isLight ? '#2f6bff' : '#7aa2f7'
const chartBg = () => ui.isLight ? '#ffffff' : '#1a1a2e'
const chartText = () => ui.isLight ? '#5b6778' : '#ccc'
const chartGrid = () => ui.isLight ? '#eef2f8' : '#2a2a3e'

const props = defineProps<{ records: any[], benchmarkCode?: string }>()
const ui = useUiStore()
const c = ref<HTMLElement>()
const benchmarkName = computed(() => props.benchmarkCode || '基准')

let chart: IChartApi | null = null
let portSeries: ISeriesApi<'Line'> | null = null
let benchSeries: ISeriesApi<'Line'> | null = null

function initChart() {
  if (!c.value || chart) return
  chart = createChart(c.value, {
    width: c.value.clientWidth || 800,
    height: 320,
    layout: { background: { type: ColorType.Solid, color: chartBg() }, textColor: chartText() },
    grid: { vertLines: { color: chartGrid() }, horzLines: { color: chartGrid() } },
    rightPriceScale: { borderColor: chartGrid() },
    timeScale: { timeVisible: false, borderColor: chartGrid() },
    crosshair: { mode: 0 },
  })
  portSeries = chart.addSeries(LineSeries, {
    color: PORT_COLOR, lineWidth: 2, priceLineVisible: true, lastValueVisible: true,
    title: '组合净值',
  })
  benchSeries = chart.addSeries(LineSeries, {
    color: BENCH_COLOR(), lineWidth: 1, priceLineVisible: true, lastValueVisible: true,
    title: '基准净值',
  })
  return chart
}

function applyTheme() {
  if (!chart) return
  chart.applyOptions({
    layout: { background: { type: ColorType.Solid, color: chartBg() }, textColor: chartText() },
    grid: { vertLines: { color: chartGrid() }, horzLines: { color: chartGrid() } },
    rightPriceScale: { borderColor: chartGrid() },
    timeScale: { borderColor: chartGrid() },
  })
  benchSeries?.applyOptions({ color: BENCH_COLOR() })
}

function toLine(records: any[], key: string) {
  return [...records]
    .sort((a, b) => (a.date || '').localeCompare(b.date || ''))
    .map((r) => ({ time: (r.date || '').slice(0, 10), value: +r[key] }))
    .filter((p) => p.time && Number.isFinite(p.value))
}

function render() {
  if (!chart || !portSeries || !benchSeries || !props.records?.length) return
  portSeries.setData(toLine(props.records, 'nav'))
  benchSeries.setData(toLine(props.records, 'benchmarkNav'))
  chart.timeScale().fitContent()
}

watch(() => ui.isLight, () => applyTheme())

watch(() => props.records, () => {
  if (!chart) initChart()
  render()
}, { deep: true })

onMounted(() => {
  initChart()
  if (props.records?.length) render()
  const resize = () => chart?.resize(c.value!.clientWidth || 800, 320)
  window.addEventListener('resize', resize)
  onUnmounted(() => { window.removeEventListener('resize', resize); chart?.remove(); chart = null })
})
</script>

<style scoped>
.nav-legend { display: flex; align-items: center; gap: 14px; font-size: 12px; color: var(--text-3); margin-bottom: 4px; }
.nav-legend .lg { display: inline-flex; align-items: center; gap: 5px; }
.nav-legend .lg.muted { color: var(--text-3); }
.nav-legend .sw { width: 12px; height: 3px; border-radius: 2px; display: inline-block; }
</style>
