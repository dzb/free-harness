<template>
  <NConfigProvider :theme="darkTheme">
    <NLayout>
      <NLayoutHeader bordered>
        <div class="hdr">
          <h2>Freeway Agent</h2>
          <NSpace>
            <NInput v-model:value="diagCode" placeholder="代码" style="width:100px" size="small"
              @keyup.enter="store.runDiagnosis(diagCode)" />
            <NButton @click="store.runDiagnosis(diagCode)" :loading="store.diagLoading" size="small" type="primary">
              诊股
            </NButton>
            <NButton @click="refresh" :loading="store.loading" size="small">行情</NButton>
            <NButton @click="collect" size="small" secondary>采集</NButton>
          </NSpace>
        </div>
      </NLayoutHeader>
      <NLayoutContent>
        <NCard v-if="store.diagnosis" size="small" class="m12">
          <template #header>
            {{ store.diagnosis.tickerName }}({{ store.diagnosis.ticker }}) 诊股报告
          </template>
          <NGrid cols="1 600:3" :x-gap="8">
            <NGi><div class="dbox" :class="store.diagnosis.decision">
              <div class="dl">{{ decisionLabel(store.diagnosis.decision) }}</div>
              <div class="dc">置信度 {{ store.diagnosis.confidence }}%</div>
            </div></NGi>
            <NGi span="2"><p class="reason">{{ store.diagnosis.reasoning }}</p></NGi>
          </NGrid>
          <NCollapse style="margin-top:8px">
            <NCollapseItem title="分析师报告" name="r">
              <div v-for="r in store.diagnosis.analystReports" :key="r.role" style="margin-bottom:6px">
                <NTag size="small" :type="r.sentiment==='bullish'?'success':r.sentiment==='bearish'?'error':'warning'">
                  {{ r.role==='market'?'技术面':'基本面' }}</NTag>
                <span style="margin-left:6px;font-size:13px">{{ r.summary }}</span>
              </div>
            </NCollapseItem>
            <NCollapseItem title="牛熊辩论" name="d">
              <pre class="debate">{{ store.diagnosis.debateSummary }}</pre>
            </NCollapseItem>
          </NCollapse>
        </NCard>

        <NGrid cols="1 800:2" :x-gap="12" class="p12">
          <NGi>
            <NCard title="自选行情" size="small">
              <NDataTable :columns="qc" :data="store.quotes" :loading="store.loading" size="small" :row-props="rp" />
            </NCard>
          </NGi>
          <NGi>
            <NCard title="选股信号" size="small">
              <template #header-extra><NButton size="tiny" @click="store.runScreener()">运行</NButton></template>
              <NDataTable :columns="sc" :data="store.signals" size="small" />
            </NCard>
          </NGi>
        </NGrid>

        <NCard title="K线图" size="small" class="m12" v-if="store.kline.length">
          <KLineChart :data="store.kline" />
        </NCard>
      </NLayoutContent>
    </NLayout>
  </NConfigProvider>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { darkTheme, NConfigProvider, NLayout, NLayoutHeader, NLayoutContent,
  NGrid, NGi, NCard, NDataTable, NButton, NSpace, NInput, NTag, NCollapse, NCollapseItem } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import KLineChart from './components/KLineChart.vue'
import { useMarketStore } from './stores/market'

const store = useMarketStore()
const diagCode = ref('600519')
const W = ['600519', '000858', '688017', '601318', '600036', '000333', '002475', '300750', '603259', '600809']

const qc: DataTableColumns = [
  { title: '代码', key: 'code', width: 80 }, { title: '名称', key: 'name', width: 80 },
  { title: '现价', key: 'curPrice', width: 70, render: (r:any) => r.curPrice?.toFixed(2) },
  { title: 'PE', key: 'peTTM', width: 60, render: (r:any) => r.peTTM?.toFixed(1) },
]
const sc: DataTableColumns = [
  { title: '代码', key: 'code', width: 70 }, { title: '得分', key: 'score', width: 50, render: (r:any) => r.score?.toFixed(0) },
  { title: '理由', key: 'reason', ellipsis: { tooltip: true } },
]
const rp = (row: any) => ({ style: 'cursor:pointer', onClick: () => store.fetchKLine(row.code) })
function decisionLabel(d: string) { return ({BUY:'买入',HOLD:'持有',SELL:'卖出'} as any)[d] || d }

onMounted(() => store.fetchBatch(W))
function refresh() { store.fetchBatch(W) }
function collect() { store.collectData().then((r:any) => alert('采集: '+r.collected+' 条')) }
</script>

<style>
body { margin:0; background:#101014; color:#ccc; }
.hdr { display:flex; align-items:center; justify-content:space-between; padding:0 12px; height:48px; }
.hdr h2 { margin:0; font-size:15px; }
.p12 { padding:12px; } .m12 { margin:12px; }
.dbox { padding:16px; border-radius:8px; text-align:center; min-width:100px; }
.dbox.BUY { background:#ef535022; border:1px solid #ef5350; }
.dbox.HOLD { background:#f0a02022; border:1px solid #f0a020; }
.dbox.SELL { background:#26a69a22; border:1px solid #26a69a; }
.dl { font-size:24px; font-weight:bold; }
.BUY .dl { color:#ef5350; } .HOLD .dl { color:#f0a020; } .SELL .dl { color:#26a69a; }
.dc { font-size:13px; color:#999; margin-top:4px; }
.reason { margin:0; line-height:1.6; font-size:14px; }
.debate { font-size:13px; white-space:pre-wrap; margin:0; }
</style>
