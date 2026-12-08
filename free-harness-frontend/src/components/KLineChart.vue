<template>
  <div ref="c" style="width:100%;height:400px"></div>
</template>

<script setup lang="ts">
import { ref, onMounted, onUnmounted, watch } from 'vue'
import { createChart, ColorType, CandlestickSeries, HistogramSeries, LineSeries } from 'lightweight-charts'
import { useUiStore } from '../stores/ui'

const props = defineProps<{ data: any[], indicators?: any }>()
const ui = useUiStore()
const chartBg = () => ui.isLight ? '#ffffff' : '#1a1a2e'
const chartText = () => ui.isLight ? '#5b6778' : '#ccc'
const chartGrid = () => ui.isLight ? '#eef2f8' : '#2a2a3e'
const c = ref<HTMLElement>()

let chart: ReturnType<typeof createChart> | null = null
let _cs: any = null, _vs: any = null
let _lineSeries: any[] = []

function initChart() {
  if (!c.value || chart) return
  chart = createChart(c.value, {
    width: c.value.clientWidth || 800, height: 400,
    layout: { background: { type: ColorType.Solid, color: chartBg() }, textColor: chartText() },
    grid: { vertLines: { color: chartGrid() }, horzLines: { color: chartGrid() } },
    timeScale: { timeVisible: true },
  })
  _cs = chart.addSeries(CandlestickSeries, {
    upColor: '#ef5350', downColor: '#26a69a',
    borderUpColor: '#ef5350', borderDownColor: '#26a69a',
    wickUpColor: '#ef5350', wickDownColor: '#26a69a',
  })
  _vs = chart.addSeries(HistogramSeries, { priceFormat: { type: 'volume' }, priceScaleId: 'vol' })
  chart.priceScale('vol').applyOptions({ scaleMargins: { top: 0.85, bottom: 0 } })
  return chart
}

function applyTheme() {
  if (!chart) return
  chart.applyOptions({
    layout: { background: { type: ColorType.Solid, color: chartBg() }, textColor: chartText() },
    grid: { vertLines: { color: chartGrid() }, horzLines: { color: chartGrid() } },
  })
}

function renderBars() {
  if (!_cs || !_vs || !props.data?.length) return
  const bars = [...props.data].sort((a: any, b: any) =>
    (a.date||a.trade_date||'').localeCompare(b.date||b.trade_date||''))
  _cs.setData(bars.map((b: any) => ({
    time: (b.date||b.trade_date||'').slice(0,10),
    open: +b.open, high: +b.high, low: +b.low, close: +b.close,
  })))
  _vs.setData(bars.map((b: any) => ({
    time: (b.date||b.trade_date||'').slice(0,10), value: +b.volume,
  })))
}

function renderOverlays() {
  if (!chart) return
  // Remove old overlays
  for (const s of _lineSeries) chart.removeSeries(s)
  _lineSeries = []
  // Add new overlays
  const ind = props.indicators
  if (!ind) return
  try {
    if (ind.ma5?.length) {
      const s = chart!.addSeries(LineSeries, { color: '#f0d060', lineWidth: 1, priceLineVisible: false, lastValueVisible: false })
      s.setData(ind.ma5.map((v:any) => ({ time: v.time, value: v.value })))
      _lineSeries.push(s)
    }
    if (ind.ma10?.length) {
      const s = chart!.addSeries(LineSeries, { color: '#80d0ff', lineWidth: 1, priceLineVisible: false, lastValueVisible: false })
      s.setData(ind.ma10.map((v:any) => ({ time: v.time, value: v.value })))
      _lineSeries.push(s)
    }
    if (ind.ma20?.length) {
      const s = chart!.addSeries(LineSeries, { color: '#e0a0ff', lineWidth: 1, priceLineVisible: false, lastValueVisible: false })
      s.setData(ind.ma20.map((v:any) => ({ time: v.time, value: v.value })))
      _lineSeries.push(s)
    }
    if (ind.boll?.length) {
      const bu = chart!.addSeries(LineSeries, { color: '#80a0ff80', lineWidth: 1, priceLineVisible: false, lastValueVisible: false })
      const bm = chart!.addSeries(LineSeries, { color: '#80a0ff', lineWidth: 1, priceLineVisible: false, lastValueVisible: false })
      const bl = chart!.addSeries(LineSeries, { color: '#80a0ff80', lineWidth: 1, priceLineVisible: false, lastValueVisible: false })
      bu.setData(ind.boll.map((v:any) => ({ time: v.time, value: v.upper })))
      bm.setData(ind.boll.map((v:any) => ({ time: v.time, value: v.middle })))
      bl.setData(ind.boll.map((v:any) => ({ time: v.time, value: v.lower })))
      _lineSeries.push(bu, bm, bl)
    }
  } catch (e) { console.error('Overlay error:', e) }
  if (chart) chart.timeScale().fitContent()
}

watch(() => ui.isLight, () => applyTheme())

watch(() => [props.data, props.indicators], () => {
  if (!props.data || props.data.length === 0) return
  if (!chart) initChart()
  renderBars()
  renderOverlays()
  if (chart) chart.timeScale().fitContent()
}, { deep: true })

onMounted(() => {
  initChart()
  if (props.data && props.data.length > 0) {
    renderBars()
    renderOverlays()
    if (chart) chart.timeScale().fitContent()
  }
  const resize = () => chart?.resize(c.value!.clientWidth||800, 400)
  window.addEventListener('resize', resize)
  onUnmounted(() => { window.removeEventListener('resize', resize); chart?.remove() })
})
</script>
