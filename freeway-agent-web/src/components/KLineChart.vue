<template>
  <div ref="container" class="chart-container"></div>
</template>

<script setup lang="ts">
import { ref, onMounted, watch, nextTick, onUnmounted } from 'vue'
import { createChart, ColorType, CrosshairMode } from 'lightweight-charts'

const props = defineProps<{ data: any[] }>()
const container = ref<HTMLElement>()

let chart: any = null
let cdl: any = null
let vol: any = null

function render(bars: any[]) {
  if (!cdl || !vol || !bars?.length) return
  const sorted = [...bars].sort((a, b) => (a.date || a.trade_date || '').localeCompare(b.date || b.trade_date || ''))
  cdl.setData(sorted.map((b: any) => ({
    time: (b.date || b.trade_date || '').slice(0, 10),
    open: +b.open, high: +b.high, low: +b.low, close: +b.close,
  })))
  vol.setData(sorted.map((b: any) => ({
    time: (b.date || b.trade_date || '').slice(0, 10),
    value: +b.volume,
  })))
  chart.timeScale().fitContent()
}

onMounted(async () => {
  await nextTick()
  if (!container.value) return
  chart = createChart(container.value, {
    width: container.value.clientWidth || 800, height: 400,
    layout: { background: { type: ColorType.Solid, color: '#1a1a2e' }, textColor: '#ccc' },
    grid: { vertLines: { color: '#2a2a3e' }, horzLines: { color: '#2a2a3e' } },
    crosshair: { mode: CrosshairMode.Normal },
    timeScale: { borderColor: '#333' },
  })
  cdl = chart.addCandlestickSeries({
    upColor: '#ef5350', downColor: '#26a69a',
    borderUpColor: '#ef5350', borderDownColor: '#26a69a',
    wickUpColor: '#ef5350', wickDownColor: '#26a69a',
  })
  vol = chart.addHistogramSeries({ priceFormat: { type: 'volume' }, priceScaleId: 'vol' })
  chart.priceScale('vol').applyOptions({ scaleMargins: { top: 0.85, bottom: 0 } })
  render(props.data)
})

watch(() => props.data, render)

const resize = () => chart && container.value && chart.resize(container.value.clientWidth || 800, 400)
window.addEventListener('resize', resize)
onUnmounted(() => { window.removeEventListener('resize', resize); chart?.remove() })
</script>

<style scoped>.chart-container { width: 100%; height: 400px; }</style>
