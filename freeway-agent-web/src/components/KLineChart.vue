<template>
  <div ref="c" style="width:100%;height:400px"></div>
</template>

<script setup lang="ts">
import { ref, onMounted, onUnmounted } from 'vue'
import { createChart, ColorType, CandlestickSeries, HistogramSeries } from 'lightweight-charts'

const props = defineProps<{ data: any[] }>()
const c = ref<HTMLElement>()

onMounted(() => {
  if (!c.value) return
  const chart = createChart(c.value, {
    width: c.value.clientWidth || 800, height: 400,
    layout: { background: { type: ColorType.Solid, color: '#1a1a2e' }, textColor: '#ccc' },
    grid: { vertLines: { color: '#2a2a3e' }, horzLines: { color: '#2a2a3e' } },
    timeScale: { timeVisible: true },
  })
  const cs = chart.addSeries(CandlestickSeries, {
    upColor: '#ef5350', downColor: '#26a69a',
    borderUpColor: '#ef5350', borderDownColor: '#26a69a',
    wickUpColor: '#ef5350', wickDownColor: '#26a69a',
  })
  const vs = chart.addSeries(HistogramSeries, { priceFormat: { type: 'volume' }, priceScaleId: 'vol' })
  chart.priceScale('vol').applyOptions({ scaleMargins: { top: 0.85, bottom: 0 } })

  if (props.data?.length) {
    const bars = [...props.data].sort((a: any, b: any) =>
      (a.date||a.trade_date||'').localeCompare(b.date||b.trade_date||''))
    cs.setData(bars.map((b: any) => ({
      time: (b.date||b.trade_date||'').slice(0,10),
      open: +b.open, high: +b.high, low: +b.low, close: +b.close,
    })))
    vs.setData(bars.map((b: any) => ({
      time: (b.date||b.trade_date||'').slice(0,10), value: +b.volume,
    })))
    chart.timeScale().fitContent()
  }

  const resize = () => chart.resize(c.value!.clientWidth||800, 400)
  window.addEventListener('resize', resize)
  onUnmounted(() => { window.removeEventListener('resize', resize); chart.remove() })
})
</script>
