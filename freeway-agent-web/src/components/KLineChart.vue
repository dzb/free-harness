<template>
  <div ref="container" class="chart-container"></div>
</template>

<script setup lang="ts">
import { ref, onMounted, watch, nextTick, onUnmounted } from 'vue'
import { createChart, ColorType, CrosshairMode } from 'lightweight-charts'

const props = defineProps<{ data: any[] }>()
const container = ref<HTMLElement>()

let chart: any = null
let candlestick: any = null
let volumeSeries: any = null

function updateData(bars: any[]) {
  if (!candlestick || !volumeSeries || !bars?.length) return
  const ohlc = bars.map((b: any) => ({
    time: b.date?.slice(0, 10) || b.trade_date?.slice(0, 10) || '',
    open: +b.open, high: +b.high, low: +b.low, close: +b.close,
  }))
  const vols = bars.map((b: any) => ({
    time: b.date?.slice(0, 10) || b.trade_date?.slice(0, 10) || '',
    value: +b.volume,
    color: (+b.close >= +b.open) ? 'rgba(239,83,80,0.3)' : 'rgba(38,166,154,0.3)',
  }))
  candlestick.setData(ohlc)
  volumeSeries.setData(vols)
  chart.timeScale().fitContent()
}

onMounted(async () => {
  await nextTick()
  if (!container.value) return

  chart = createChart(container.value, {
    width: container.value.clientWidth || 800,
    height: 400,
    layout: { background: { type: ColorType.Solid, color: '#1a1a2e' }, textColor: '#ccc' },
    grid: { vertLines: { color: '#2a2a3e' }, horzLines: { color: '#2a2a3e' } },
    crosshair: { mode: CrosshairMode.Normal },
    timeScale: { borderColor: '#333' },
  })

  candlestick = chart.addCandlestickSeries({
    upColor: '#ef5350', downColor: '#26a69a',
    borderUpColor: '#ef5350', borderDownColor: '#26a69a',
    wickUpColor: '#ef5350', wickDownColor: '#26a69a',
  })
  volumeSeries = chart.addHistogramSeries({
    color: '#385263', priceFormat: { type: 'volume' }, priceScaleId: 'volume',
  })
  chart.priceScale('volume').applyOptions({ scaleMargins: { top: 0.85, bottom: 0 } })

  // Apply data if already loaded
  if (props.data?.length) updateData(props.data)
})

watch(() => props.data, (bars) => { if (bars) updateData(bars) })

const resize = () => { if (chart && container.value) chart.resize(container.value.clientWidth || 800, 400) }
window.addEventListener('resize', resize)
onUnmounted(() => { window.removeEventListener('resize', resize); if (chart) chart.remove() })
</script>

<style scoped>.chart-container { width: 100%; height: 400px; }</style>
