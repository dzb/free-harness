<template>
  <NSpace vertical :size="16">
    <NCard size="small" title="对话记录">
      <p class="muted">导出当前会话的完整记录（含工具轨迹/附件名）。Markdown 适合阅读，JSON 适合归档/二次处理。</p>
      <div class="inline-row">
        <NButton size="small" type="primary" :loading="busy === 'chat-md'" @click="chat('md')">导出 Markdown</NButton>
        <NButton size="small" secondary :loading="busy === 'chat-json'" @click="chat('json')">导出 JSON</NButton>
        <span class="muted">当前会话：{{ currentSession || '服务端当前会话' }}</span>
      </div>
    </NCard>

    <NCard size="small" title="诊断历史">
      <p class="muted">按股票导出诊断账本；正式口径默认排除 pm-loop（快速诊股），需要时选“全部”。</p>
      <div class="inline-row" style="flex-wrap:wrap">
        <NInput v-model:value="diagCode" size="small" placeholder="6 位代码，如 600519" style="width:150px" />
        <NSelect v-model:value="diagFormat" size="small" style="width:100px"
          :options="[{ label: 'CSV', value: 'csv' }, { label: 'JSON', value: 'json' }]" />
        <NSelect v-model:value="diagScope" size="small" style="width:120px"
          :options="[{ label: '正式诊断', value: 'formal' }, { label: '全部（含快速）', value: 'all' }]" />
        <NInput v-model:value="diagLimit" size="small" placeholder="条数" style="width:90px" />
        <NButton size="small" type="primary" :loading="busy === 'diag'" @click="diagnosis">导出</NButton>
      </div>
    </NCard>

    <NCard size="small" title="持仓与成交">
      <p class="muted">导出账户的持仓与最近 500 条成交（CSV 可被 Excel 直接打开）。</p>
      <div class="inline-row">
        <NSelect v-model:value="portfolioAccount" size="small" style="width:180px"
          :options="accountStore.accounts.map(a => ({ label: a.name || a.id, value: a.id }))" />
        <NButton size="small" type="primary" :loading="busy === 'portfolio-csv'" @click="portfolio('csv')">导出 CSV</NButton>
        <NButton size="small" secondary :loading="busy === 'portfolio-json'" @click="portfolio('json')">导出 JSON</NButton>
      </div>
    </NCard>

    <NCard size="small" title="回测与报告">
      <p class="muted">回测导出最近一次结果；研究报告从既有 /api/reports 下载。</p>
      <div class="inline-row" style="flex-wrap:wrap">
        <NButton size="small" type="primary" :loading="busy === 'backtest-json'" @click="backtest('json')">回测 JSON</NButton>
        <NButton size="small" secondary :loading="busy === 'backtest-csv'" @click="backtest('csv')">回测 CSV</NButton>
        <a class="link" href="/api/reports" target="_blank" rel="noopener">研究报告列表</a>
      </div>
    </NCard>

    <p v-if="error" class="err">{{ error }}</p>
    <p v-if="message" class="ok">{{ message }}</p>
  </NSpace>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NButton, NCard, NInput, NSelect, NSpace } from 'naive-ui'
import { useAccountStore } from '../../stores/account'

const accountStore = useAccountStore()
const busy = ref('')
const error = ref('')
const message = ref('')

const diagCode = ref('')
const diagFormat = ref<'csv' | 'json'>('csv')
const diagScope = ref<'formal' | 'all'>('formal')
const diagLimit = ref('50')
const portfolioAccount = ref(accountStore.activeId || 'default')

const currentSession = computed(() => localStorage.getItem('chat_session_id') || '')
const chatUser = computed(() => localStorage.getItem('chat_session') || 'local')

onMounted(() => { void accountStore.load() })

function query(params: Record<string, string | undefined>): string {
  return Object.entries(params)
    .filter(([, v]) => v !== undefined && v !== '')
    .map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(v as string)}`)
    .join('&')
}

async function download(url: string, fallback: string, key: string) {
  error.value = ''
  message.value = ''
  busy.value = key
  try {
    const r = await fetch(url)
    if (!r.ok) {
      const body = await r.json().catch(() => ({}))
      throw new Error(body.error || `HTTP ${r.status}`)
    }
    const blob = await r.blob()
    const disp = r.headers.get('content-disposition') || ''
    const m = /filename="?([^";]+)"?/i.exec(disp)
    const filename = m?.[1] || fallback
    const href = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = href
    a.download = filename
    a.click()
    URL.revokeObjectURL(href)
    message.value = '已开始下载：' + filename
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    busy.value = ''
  }
}

function chat(format: 'md' | 'json') {
  void download('/api/export/chat?' + query({
    sessionId: currentSession.value,
    userId: chatUser.value,
    accountId: accountStore.activeId,
    format,
  }), `chat.${format}`, `chat-${format}`)
}

function diagnosis() {
  const code = diagCode.value.trim()
  if (!/^\d{6}$/.test(code)) { error.value = '请输入 6 位股票代码'; return }
  void download('/api/export/diagnosis?' + query({
    code, style: 'value', limit: diagLimit.value || '50',
    scope: diagScope.value, format: diagFormat.value,
  }), `diagnosis-${code}.${diagFormat.value}`, 'diag')
}

function portfolio(format: 'csv' | 'json') {
  void download('/api/export/portfolio?' + query({
    account: portfolioAccount.value,
    format,
  }), `portfolio-${portfolioAccount.value}.${format}`, `portfolio-${format}`)
}

function backtest(format: 'csv' | 'json') {
  void download('/api/export/backtest?' + query({ format }),
    `backtest-latest.${format}`, `backtest-${format}`)
}
</script>

<style scoped>
.muted { color: var(--text-3); font-size: 12px; line-height: 1.6; margin: 0 0 8px; }
.inline-row { display: flex; gap: 8px; align-items: center; }
.err { color: var(--danger); font-size: 12px; }
.ok { color: var(--success); font-size: 12px; }
.link { color: var(--accent); font-size: 12px; text-decoration: none; }
.link:hover { text-decoration: underline; }
</style>
