<template>
  <NConfigProvider :theme="darkTheme">
    <NLayout>
      <NLayoutHeader bordered>
        <div class="header">
          <h2>Freeway Agent</h2>
          <NSpace>
            <NButton @click="refresh" :loading="store.loading">刷新</NButton>
            <NButton @click="collect" secondary>采集数据</NButton>
          </NSpace>
        </div>
      </NLayoutHeader>

      <NLayoutContent>
        <NGrid cols="1 800:2" :x-gap="12" class="p12">
          <NGi>
            <NCard title="自选行情" size="small">
              <NDataTable :columns="quoteCols" :data="store.quotes" :loading="store.loading"
                size="small" :row-props="rowProps" />
            </NCard>
          </NGi>
          <NGi>
            <NCard title="选股信号" size="small">
              <NDataTable :columns="signalCols" :data="store.signals" size="small" />
              <template #header-extra>
                <NButton size="tiny" @click="screen" :loading="store.loading">运行</NButton>
              </template>
            </NCard>
          </NGi>
        </NGrid>

        <NCard title="K线图" size="small" class="m12" v-if="store.kline.length > 0">
          <KLineChart :data="store.kline" />
        </NCard>
      </NLayoutContent>
    </NLayout>
  </NConfigProvider>
</template>

<script setup lang="ts">
import { onMounted } from 'vue'
import { darkTheme, NConfigProvider, NLayout, NLayoutHeader, NLayoutContent,
  NGrid, NGi, NCard, NDataTable, NButton, NSpace } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import KLineChart from './components/KLineChart.vue'
import { useMarketStore } from './stores/market'

const store = useMarketStore()

const WATCHLIST = ['600519', '000858', '688017', '601318', '600036',
  '000333', '002475', '300750', '603259', '600809']

const quoteCols: DataTableColumns = [
  { title: '代码', key: 'code', width: 80 },
  { title: '名称', key: 'name', width: 80 },
  { title: '现价', key: 'curPrice', width: 70, render: (r: any) => r.curPrice?.toFixed(2) },
  { title: 'PE', key: 'peTTM', width: 60, render: (r: any) => r.peTTM?.toFixed(1) },
  { title: 'PB', key: 'pb', width: 60, render: (r: any) => r.pb?.toFixed(2) },
  { title: '市值(亿)', key: 'totalValue', width: 80, render: (r: any) => r.totalValue?.toFixed(1) },
]
const signalCols: DataTableColumns = [
  { title: '代码', key: 'code', width: 70 },
  { title: '信号', key: 'screenerName', width: 100 },
  { title: '得分', key: 'score', width: 60, render: (r: any) => r.score?.toFixed(0) },
  { title: '理由', key: 'reason' },
]
const rowProps = (row: any) => ({ style: 'cursor:pointer', onClick: () => fetchKLine(row.code) })

onMounted(refresh)
function refresh() { store.fetchBatch(WATCHLIST) }
function fetchKLine(code: string) { store.fetchKLine(code) }
function screen() { store.runScreener() }
function collect() { store.collectData().then((r: any) => alert(`采集完成: ${r.collected} 条`)) }
</script>

<style>
body { margin: 0; background: #101014; color: #ccc; }
.header { display: flex; align-items: center; justify-content: space-between; padding: 0 16px; }
.header h2 { margin: 0; font-size: 16px; }
.p12 { padding: 12px; }
.m12 { margin: 12px; }
</style>
