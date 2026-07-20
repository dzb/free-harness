<template>
  <NCard size="small" title="设置">
    <NSpace vertical :size="16" style="max-width:480px">
      <div>
        <label style="display:block;font-size:13px;color:#888;margin-bottom:4px">默认市场</label>
        <NSelect v-model:value="uiStore.defaultMarket" :options="mktOptions" size="small" @update:value="saveMkt" />
      </div>
      <div>
        <label style="display:block;font-size:13px;color:#888;margin-bottom:4px">默认诊股模式</label>
        <NSelect v-model:value="uiStore.defaultDiagMode" :options="diagModeOptions" size="small" @update:value="saveDiagMode" />
      </div>
      <div>
        <label style="display:block;font-size:13px;color:#888;margin-bottom:4px">投资风格</label>
        <NSelect v-model:value="uiStore.defaultInvestStyle" :options="investStyleOptions" size="small" @update:value="saveStyle" />
      </div>
    </NSpace>
  </NCard>
</template>

<script setup lang="ts">
import { NCard, NSpace, NSelect } from 'naive-ui'
import { useUiStore } from '../stores/ui'

const uiStore = useUiStore()

const mktOptions = [
  { label: 'A股', value: 'CN' },
  { label: '美股', value: 'US' },
  { label: '港股', value: 'HK' },
]
const diagModeOptions = [
  { label: '深度诊股', value: 'full' },
  { label: '快速诊股', value: 'light' },
]
const investStyleOptions = [
  { label: '价值投资', value: 'value' },
  { label: '趋势投资', value: 'momentum' },
  { label: '成长投资(GARP)', value: 'garp' },
  { label: '量化策略', value: 'quant' },
]

function saveMkt(v: string) { localStorage.setItem('defaultMarket', v) }
function saveDiagMode(v: string) { localStorage.setItem('defaultDiagMode', v) }
function saveStyle(v: string) { localStorage.setItem('defaultInvestStyle', v) }
</script>
