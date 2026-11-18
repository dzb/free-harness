<template>
  <NLayoutHeader bordered>
    <div class="hdr">
      <div class="hdr-l">
        <h2>Freeway Harness</h2>
        <span class="hdr-market">A股</span>
        <span class="hdr-health" v-if="healthTopics.length">
          <span v-for="t in healthTopics" :key="t.topic" class="health-dot"
            :class="{ ok: t.ok === true, warn: t.ok === null, fail: t.ok === false }"
            :title="topicLabel(t.topic) + (t.ok === true ? ' ✓' : t.ok === null ? ' ⚠ no data' : ' ✗ ' + (t.err||''))"></span>
        </span>
      </div>
      <NSpace align="center" :size="8">
        <NSelect v-model:value="accountStore.activeId"
          :options="accountStore.accounts.map((a: any) => ({ label: a.name + ' (' + a.investStyle + ')', value: a.id }))"
          size="tiny" style="width:150px" :loading="accountStore.loading"
          @update:value="() => marketStore.fetchQuotes()" />
        <NInput v-model:value="diagCode" :placeholder="diagPlaceholder" style="width:120px" size="small"
          :disabled="diagStore.diagLoading" @keyup.enter="goDiagnosis" />
        <NSelect v-model:value="diagMode" :options="diagModeOptions" size="tiny" style="width:60px" />
        <NSelect v-model:value="investStyle" :options="investStyleOptions" size="tiny" style="width:80px" />
        <NButton @click="goDiagnosis" :loading="diagStore.diagLoading" :disabled="diagStore.diagLoading" size="small" type="primary">
          诊股
        </NButton>
        <NButton v-if="diagStore.diagLoading" @click="diagStore.cancelDiagnosis()" size="small" type="warning" secondary>
          ✕ 取消
        </NButton>
        <NButton @click="uiStore.toggleTheme" size="small" secondary :title="uiStore.isLight ? '切暗色' : '切日间'">
          {{ uiStore.isLight ? '☀' : '☾' }}
        </NButton>
        <router-link to="/chat">
          <NButton size="small" secondary>对话</NButton>
        </router-link>
        <router-link to="/agent">
          <NButton size="small" secondary>Agent</NButton>
        </router-link>
        <NButton @click="refresh" :loading="marketStore.loading" :disabled="diagStore.diagLoading" size="small">刷新</NButton>
        <NToolInvoke tool="ensure_data" :label="dataReady ? '数据 ✓' : '数据就绪'"
          :args="diagCode ? { code: diagCode, topics: 'kline,fundamentals' } : {}"
          :type="dataReady ? 'success' : 'warning'" :disabled="diagStore.diagLoading"
          style="align-self:center" />
        <router-link to="/batch">
          <NButton size="small" type="primary" secondary :disabled="diagStore.diagLoading">
            批量评分
          </NButton>
        </router-link>
        <router-link to="/backtest">
          <NButton size="small" secondary>回测</NButton>
        </router-link>
        <div class="notif-stack" v-if="notifStore.notifications.length">
          <div v-for="(n,i) in notifStore.notifications.slice(0,3)" :key="i" class="notif-item"
            :class="{ 'notif-warn': n.type.includes('failed') || n.type.includes('alert'), 'notif-ok': n.type.includes('done') }">
            {{ n.message }}
          </div>
        </div>
      </NSpace>
    </div>
  </NLayoutHeader>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { NLayoutHeader, NSpace, NInput, NSelect, NButton } from 'naive-ui'
import { useMarketStore } from '../../stores/market'
import { useDiagnosisStore } from '../../stores/diagnosis'
import { useNotificationStore } from '../../stores/notification'
import { useUiStore } from '../../stores/ui'
import NToolInvoke from '../agent/NToolInvoke.vue'
import { useAccountStore } from '../../stores/account'

const marketStore = useMarketStore()
const diagStore = useDiagnosisStore()
const notifStore = useNotificationStore()
const uiStore = useUiStore()
const accountStore = useAccountStore()

const diagCode = ref(marketStore.selectedCode || '600519')
watch(() => marketStore.selectedCode, (v) => { if (v) diagCode.value = v })
const diagMode = ref(uiStore.defaultDiagMode || 'full')
const diagModeOptions = [{label:'深',value:'full'},{label:'浅',value:'light'}]
const investStyle = ref(uiStore.defaultInvestStyle || 'value')
const investStyleOptions = [
  {label:'价投',value:'value'},{label:'趋势',value:'momentum'},
  {label:'成长',value:'garp'},{label:'量化',value:'quant'}
]

const healthTopics = ref<{topic:string, ok:boolean | null, err?:string}[]>([])

const diagPlaceholder = computed(() =>
  '600519')

async function goDiagnosis() {
  if (!diagCode.value) return
  // 先检查 LLM 是否可用,避免 SSE 连上即失效
  try {
    const r = await fetch('/api/analysis/health')
    const health = await r.json()
    if (health.llm !== 'configured') {
      diagStore.diagnosis = { error: 'LLM 未配置', help: '请设置 DEEPSEEK_API_KEY 或 LLM_API_KEY 后重启' }
      return
    }
  } catch (e) {
    // 联网失败也试,后端可能自愈
  }
  diagStore.runDiagnosis(diagCode.value, marketStore.activeMarket, diagMode.value, investStyle.value)
}

async function fetchHealth() {
  try {
    const r = await fetch('/api/datafeed')
    const data = await r.json()
    healthTopics.value = Object.entries(data.topics || {})
      .filter(([k,_]) => k !== 'empty')
      .map(([k,v]: [string,any]) => {
        if (typeof v === 'boolean') return { topic: k, ok: v }
        if (v.registered === false) return { topic: k, ok: false as const, err: 'no adapter' }
        if (v.error) return { topic: k, ok: false as const, err: v.error }
        if (v.available) return { topic: k, ok: true as const }
        return { topic: k, ok: null, err: 'no data' }
      })
  } catch (e: any) { /* ignore */ }
}

function topicLabel(t: string) {
  return ({ QUOTE: '行情', KLINE_DAILY: 'K线', KLINE_WEEKLY: '周K', KLINE_MONTHLY: '月K', NEWS: '新闻', FINANCIALS: '财务', SENTIMENT: '情绪', FUND_FLOW: '资金', SIGNALS: '信号', INDUSTRY: '行业' } as any)[t] || t
}

function refresh() { marketStore.fetchQuotes() }
// 数据就绪徽标：resolve_data 只读决策（按钮渲染为工具投影的入口态）
import { invokeTool } from '../../api/tools'
const dataReady = ref<boolean | null>(null)
let readySeq = 0
let readyTimer: ReturnType<typeof setTimeout> | null = null
function checkDataReady() {
  const code = diagCode.value
  if (!code) { dataReady.value = null; return }
  const seq = ++readySeq
  invokeTool('resolve_data', { code })
    .then((r) => {
      if (seq !== readySeq) return   // 乱序响应丢弃（仅最后一次生效）
      // 只看 KLINE/FUNDAMENTALS 口径（与 ensure_data 按钮一致，审计 P2-11）
      const klineBad = r.result.includes('KLINE') &&
        (r.result.split('KLINE')[1] ?? '').match(/MISSING|STALE/)
      const fundBad = r.result.includes('FUNDAMENTALS') &&
        (r.result.split('FUNDAMENTALS')[1] ?? '').match(/MISSING|STALE/)
      dataReady.value = !(klineBad || fundBad)
    })
    .catch(() => { if (seq === readySeq) dataReady.value = null })
}
watch(diagCode, () => {
  dataReady.value = null
  if (readyTimer) clearTimeout(readyTimer)
  readyTimer = setTimeout(checkDataReady, 400)   // 防抖：每字符一次 invoke 太重（审计 P1-8）
})

onMounted(() => { accountStore.load(); fetchHealth(); checkDataReady() })
</script>
