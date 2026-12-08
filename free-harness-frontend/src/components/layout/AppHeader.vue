<template>
  <NLayoutHeader bordered class="app-header">
    <div class="hdr">
      <div class="hdr-brand">
        <div class="brand-mark">FH</div>
        <div class="brand-text">
          <h2>Freeway Harness</h2>
          <span class="brand-sub">A股研究 · Agent 工作台</span>
        </div>
        <span class="market-pill">A股</span>
        <span v-if="healthTopics.length > 5" class="health-chip"
          :class="{ bad: healthBad, warn: healthWarn }" :title="healthTitle">
          <span class="health-chip-dot"></span>数据源 {{ healthOk }}/{{ healthTopics.length }}
        </span>
        <span class="hdr-health" v-else-if="healthTopics.length">
          <span v-for="t in healthTopics" :key="t.topic" class="health-dot"
            :class="{ ok: t.ok === true, warn: t.ok === null, fail: t.ok === false }"
            :title="topicLabel(t.topic) + (t.ok === true ? ' ✓' : t.ok === null ? ' ⚠ no data' : ' ✗ ' + (t.err || ''))"></span>
        </span>
      </div>

      <nav class="hdr-nav" aria-label="主导航">
        <router-link to="/" class="nav-link" exact-active-class="is-active">概览</router-link>
        <router-link to="/chat" class="nav-link" active-class="is-active">对话</router-link>
        <router-link to="/agent" class="nav-link" active-class="is-active">Agent</router-link>
        <router-link to="/batch" class="nav-link" active-class="is-active">批量</router-link>
        <router-link to="/backtest" class="nav-link" active-class="is-active">回测</router-link>
        <router-link to="/sector" class="nav-link" active-class="is-active">板块</router-link>
      </nav>

      <div class="hdr-actions">
        <NSelect v-model:value="accountStore.activeId" class="account-select"
          :options="accountStore.accounts.map((a: any) => ({ label: a.name + ' (' + a.investStyle + ')', value: a.id }))"
          size="small" :loading="accountStore.loading"
          @update:value="() => marketStore.fetchQuotes()" />

        <div class="diag-box">
          <NInput ref="diagInputRef" v-model:value="diagCode" :placeholder="diagPlaceholder" class="code-input"
            size="small" :disabled="diagStore.diagLoading" @keyup.enter="goDiagnosis" />
          <NSelect v-model:value="diagMode" :options="diagModeOptions" size="small" class="mode-select" />
          <NSelect v-model:value="investStyle" :options="investStyleOptions" size="small" class="style-select" />
          <NButton @click="goDiagnosis" :loading="diagStore.diagLoading" :disabled="diagStore.diagLoading"
            size="small" type="primary">诊股</NButton>
          <NButton v-if="diagStore.diagLoading" @click="diagStore.cancelDiagnosis()" size="small" quaternary>取消</NButton>
        </div>

        <div class="hdr-utils">
          <NButton @click="refresh" :loading="marketStore.loading" :disabled="diagStore.diagLoading"
            size="small" quaternary circle title="刷新行情">↻</NButton>
          <NToolInvoke tool="ensure_data" :label="dataReady ? '数据 ✓' : '数据就绪'"
            :args="diagCode ? { code: diagCode, topics: 'kline,fundamentals' } : {}"
            :type="dataReady ? 'success' : 'warning'" :disabled="diagStore.diagLoading" />
          <NButton @click="uiStore.toggleTheme" size="small" quaternary circle
            :title="uiStore.isLight ? '切到暗色' : '切到日间'">
            {{ uiStore.isLight ? '☀' : '☾' }}
          </NButton>
          <router-link to="/settings" class="settings-link" title="设置">⚙</router-link>
        </div>
      </div>
    </div>

    <div class="notif-stack" v-if="notifStore.notifications.length">
      <div v-for="(n, i) in notifStore.notifications.slice(0, 3)" :key="i" class="notif-item"
        :class="{ 'notif-warn': n.type.includes('failed') || n.type.includes('alert'), 'notif-ok': n.type.includes('done') }">
        {{ n.message }}
      </div>
    </div>
  </NLayoutHeader>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { NLayoutHeader, NInput, NSelect, NButton } from 'naive-ui'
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

const diagInputRef = ref<any>(null)
function focusDiagInput() { diagInputRef.value?.focus?.() }
const diagCode = ref(marketStore.selectedCode || '600519')
watch(() => marketStore.selectedCode, (v) => { if (v) diagCode.value = v })
const diagMode = ref(uiStore.defaultDiagMode || 'full')
const diagModeOptions = [{ label: '深', value: 'full' }, { label: '浅', value: 'light' }]
const investStyle = ref(uiStore.defaultInvestStyle || 'value')
const investStyleOptions = [
  { label: '价投', value: 'value' }, { label: '趋势', value: 'momentum' },
  { label: '成长', value: 'garp' }, { label: '量化', value: 'quant' },
]

const healthTopics = ref<{ topic: string, ok: boolean | null, err?: string }[]>([])
const healthOk = computed(() => healthTopics.value.filter(t => t.ok === true).length)
const healthBad = computed(() => healthTopics.value.some(t => t.ok === false))
const healthWarn = computed(() => !healthBad.value && healthTopics.value.some(t => t.ok === null))
const healthTitle = computed(() => healthTopics.value
  .map(t => `${topicLabel(t.topic)}: ${t.ok === true ? '正常' : t.ok === null ? '无数据' : '异常' + (t.err ? '（' + t.err + '）' : '')}`)
  .join('\n'))

const diagPlaceholder = computed(() => '600519')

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
      .filter(([k, _]) => k !== 'empty')
      .map(([k, v]: [string, any]) => {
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
  // resolve_data 已并入 data_status（工具面收敛）：状态词 LOCAL_HIT/STALE/MISSING
  invokeTool('data_status', { code })
    .then((r) => {
      if (seq !== readySeq) return   // 乱序响应丢弃（仅最后一次生效）
      const statusOf = (topic: string) =>
        r.result.match(new RegExp(topic + ':\\s*([A-Z_]+)'))?.[1] ?? ''
      // 只看 KLINE/FUNDAMENTALS 口径（与 ensure_data 按钮一致，审计 P2-11）
      dataReady.value = statusOf('KLINE') === 'LOCAL_HIT'
        && statusOf('FUNDAMENTALS') === 'LOCAL_HIT'
    })
    .catch(() => { if (seq === readySeq) dataReady.value = null })
}
watch(diagCode, () => {
  dataReady.value = null
  if (readyTimer) clearTimeout(readyTimer)
  readyTimer = setTimeout(checkDataReady, 400)   // 防抖：每字符一次 invoke 太重（审计 P1-8）
})

onMounted(() => {
  window.addEventListener('fh-focus-stock', focusDiagInput)
  accountStore.load()
  fetchHealth()
  checkDataReady()
})
onBeforeUnmount(() => window.removeEventListener('fh-focus-stock', focusDiagInput))
</script>

<style scoped>
.app-header { padding: 0; background: var(--surface); border-bottom: 1px solid var(--border); }
.hdr {
  display: flex; align-items: center; gap: 18px;
  min-height: 58px; padding: 8px 20px; flex-wrap: wrap;
}
.hdr-brand { display: flex; align-items: center; gap: 10px; min-width: 0; }
.brand-mark {
  width: 30px; height: 30px; border-radius: 9px;
  display: grid; place-items: center;
  background: linear-gradient(135deg, color-mix(in srgb, var(--accent) 85%, #fff), var(--accent));
  color: #fff; font-size: 11px; font-weight: 800; letter-spacing: .04em;
  box-shadow: 0 4px 12px var(--accent-soft);
}
.brand-text { display: flex; flex-direction: column; line-height: 1.15; }
.hdr h2 { margin: 0; font-size: 15px; font-weight: 700; white-space: nowrap; color: var(--text); }
.brand-sub { font-size: 10px; color: var(--text-3); white-space: nowrap; }
.market-pill {
  font-size: 10px; font-weight: 600; color: var(--accent);
  background: var(--accent-soft); border: 1px solid color-mix(in srgb, var(--accent) 30%, transparent);
  border-radius: 999px; padding: 2px 8px; white-space: nowrap;
}
.hdr-health { display: inline-flex; align-items: center; gap: 4px; margin-left: 2px; }
.health-dot { width: 6px; height: 6px; border-radius: 50%; background: var(--text-3); flex-shrink: 0; }
.health-dot.ok { background: var(--success); }
.health-dot.warn { background: var(--warning); }
.health-dot.fail { background: var(--danger); }
/* 主题多时 dots 会糊成一条虚线 → 收敛成单个计数徽标（悬停看明细） */
.health-chip {
  display: inline-flex; align-items: center; gap: 5px;
  font-size: 10px; color: var(--text-2);
  padding: 2px 8px; border-radius: 999px;
  background: var(--surface-2); border: 1px solid var(--border);
  white-space: nowrap; cursor: default;
}
.health-chip-dot { width: 6px; height: 6px; border-radius: 50%; background: var(--success); }
.health-chip.warn .health-chip-dot { background: var(--warning); }
.health-chip.bad .health-chip-dot { background: var(--danger); }

.hdr-nav { display: flex; align-items: center; gap: 2px; flex: 1; min-width: 0; overflow-x: auto; }
.nav-link {
  color: var(--text-2); text-decoration: none; font-size: 13px; font-weight: 500;
  padding: 6px 11px; border-radius: 8px; white-space: nowrap; transition: .16s ease;
}
.nav-link:hover { color: var(--text); background: var(--surface-2); }
.nav-link.is-active { color: var(--text); background: var(--surface-3); box-shadow: inset 0 -2px 0 var(--accent); }

.hdr-actions { display: flex; align-items: center; gap: 8px; margin-left: auto; }
.account-select { width: 142px; }
.diag-box {
  display: flex; align-items: center; gap: 4px;
  padding: 3px; border: 1px solid var(--border); border-radius: 10px; background: var(--surface-2);
}
.code-input { width: 106px; }
.mode-select { width: 58px; }
.style-select { width: 72px; }
.hdr-utils { display: flex; align-items: center; gap: 4px; }
.settings-link {
  color: var(--text-3); text-decoration: none; font-size: 16px; padding: 4px 6px;
  border-radius: 7px; transition: .16s ease;
}
.settings-link:hover { color: var(--text); background: var(--surface-2); }
.notif-stack { position: fixed; bottom: 16px; right: 16px; z-index: 9999; display: flex; flex-direction: column; gap: 6px; max-width: 340px; }
.notif-item { font-size: 12px; padding: 8px 12px; border-radius: 10px; background: var(--surface-2); border: 1px solid var(--border); color: var(--text-2); line-height: 1.5; box-shadow: var(--shadow); }
.notif-item.notif-warn { border-color: color-mix(in srgb, var(--danger) 45%, transparent); background: var(--danger-soft); color: var(--danger); }
.notif-item.notif-ok { border-color: color-mix(in srgb, var(--success) 45%, transparent); background: var(--success-soft); color: var(--success); }

@media (max-width: 1280px) {
  .hdr { gap: 10px; padding: 8px 14px; }
  .account-select { width: 120px; }
  .brand-sub { display: none; }
}
@media (max-width: 1024px) {
  .hdr-nav { order: 3; flex-basis: 100%; padding-bottom: 2px; }
  .mode-select, .style-select { display: none; }
  .code-input { width: 90px; }
}
@media (max-width: 720px) {
  .account-select { display: none; }
  .brand-text h2 { font-size: 14px; }
  .diag-box { flex: 1; }
  .code-input { flex: 1; width: auto; }
  .hdr-utils :deep(.n-button) { display: none; }
  .settings-link { display: none; }
}
</style>
