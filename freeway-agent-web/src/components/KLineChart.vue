<template>
  <div ref="container" class="chart-container"></div>
</template>

<script setup lang="ts">
import { ref, onMounted, watch, onUnmounted } from 'vue'
import { createChart, ColorType, CrosshairMode } from 'lightweight-charts'

const props = defineProps<{ data: any[]; loading?: boolean }>()
const container = ref<HTMLElement>()

let chart: any = null

onMounted(() => {
  if (!container.value) return
  chart = createChart(container.value, {
    width: container.value.clientWidth,
    height: 400,
    layout: { background: { type: ColorType.Solid, color: '#1a1a2e' }, textColor: '#ccc' },
    grid: { vertLines: { color: '#2a2a3e' }, horzLines: { color: '#2a2a3e' } },
    crosshair: { mode: CrosshairMode.Normal },
    timeScale: { borderColor: '#333' },
  })

  const candlestick = chart.addCandlestickSeries({
    upColor: '#ef5350', downColor: '#26a69a',
    borderUpColor: '#ef5350', borderDownColor: '#26a69a',
    wickUpColor: '#ef5350', wickDownColor: '#26a69a',
  })

  const volumeSeries = chart.addHistogramSeries({
    color: '#385263', priceFormat: { type: 'volume' },
    priceScaleId: 'volume',
  })
  chart.priceScale('volume').applyOptions({ scaleMargins: { top: 0.85, bottom: 0 } })

  watch(() => props.data, (bars: any[]) => {
    if (!bars || bars.length === 0) return
    const ohlc = bars.map((b: any) => ({
      time: (b.date || b.trade_date || ''),
      open: b.open, high: b.high, low: b.low, close: b.close,
    }))
    const vols = bars.map((b: any) => ({
      time: (b.date || b.trade_date || ''), value: b.volume,
      color: (b.close || 0) >= (b.open || 0) ? '#ef535044' : '#26a69a44',
    }))
    candlestick.setData(ohlc)
    volumeSeries.setData(vols)
    chart.timeScale().fitContent()
  }, { immediate: true })

  const resize = () => { if (chart && container.value) chart.resize(container.value.clientWidth, 400) }
  window.addEventListener('resize', resize)
  onUnmounted(() => { window.removeEventListener('resize', resize); if (chart) chart.remove() })
})
</script>

<style scoped>.chart-container { width: 100%; min-height: 400px; }</style>
