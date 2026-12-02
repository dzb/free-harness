<script setup lang="ts">
/**
 * 设置页（docs/first-run.md §7）。**不是首启门**：任意时刻可进，保存即热生效；
 * 未就绪时它同时承担"准备进度"展示。
 *
 * 门禁：数据未就绪不进主界面；本页负责 LLM 提示、自选确认、快速采集进度。
 * 长任务全部由服务端状态驱动（/api/boot/status），刷新可续。
 */
import { computed, onMounted, onBeforeUnmount, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { NButton, NCard, NInput, NSelect, NSwitch, NTag } from 'naive-ui'
import { overallPercent, useBootStore } from '../stores/boot'

const boot = useBootStore()
const router = useRouter()
const route = useRoute()
const newCode = ref('')
const actionError = ref('')

// LLM 配置入口（/setup 内配置，保存即热生效）
const apiKey = ref('')
const baseUrlInput = ref('')
const providerId = ref('')
const deepModel = ref('')
const providers = ref<{
  id: string; label: string; baseUrl: string; fastModel: string; deepModel: string; keyOptional?: boolean
}[]>([])
const savingKey = ref(false)
const keyMsg = ref('')

async function fetchProviders() {
  try {
    const r = await fetch('/api/setup/providers')
    const body = await r.json()
    providers.value = body.providers || []
  } catch {
    providers.value = []
  }
}

/** 选供应商 → 预填 baseUrl 与默认模型（仍可手改）。 */
function applyProvider(id: string) {
  const p = providers.value.find((x) => x.id === id)
  if (!p) return
  baseUrlInput.value = p.baseUrl
  if (p.fastModel) modelValue.value = p.fastModel
  deepModel.value = p.deepModel || p.fastModel || ''
}

async function saveKey() {
  actionError.value = ''
  keyMsg.value = ''
  const provider = providers.value.find((x) => x.id === providerId.value)
  if (!apiKey.value.trim() && !provider?.keyOptional) {
    actionError.value = '请输入 API Key'
    return
  }
  savingKey.value = true
  try {
    await boot.saveLlmKey(apiKey.value, baseUrlInput.value, {
      providerId: providerId.value || undefined,
      fastModel: modelValue.value.trim() || undefined,
      deepModel: deepModel.value.trim() || undefined,
    })
    apiKey.value = ''
    void fetchModels()
    // 保存 ≠ 可用：保存后立刻做一次真实 chat 校验，把 401 暴露在这里而不是聊天里
    try {
      const r = await fetch('/api/setup/test', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ target: 'llm' }),
      })
      const body = (await r.json()) as { ok?: boolean; detail?: string; latencyMs?: number }
      keyMsg.value = body.ok
        ? `已保存，连通性校验通过（${body.latencyMs ?? 0}ms）`
        : `已保存，但校验失败：${body.detail ?? '未知错误'}`
    } catch {
      keyMsg.value = '已保存；连通性校验请求失败'
    }
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : String(e)
  } finally {
    savingKey.value = false
  }
}

// ── 联网（搜索凭据 + 开关）与统一设置状态 ──────────────────
interface SetupStatus {
  llm: { configured: boolean; masked: string | null; providerId?: string; baseUrl: string; fastModel: string; deepModel: string }
  search: {
    configured: boolean; masked: string | null; baseUrl: string; backends: string[]
    providers: { name: string; configured: boolean }[]; effective: string[]
  }
  webTools: { enabled: boolean }
}

const setup = ref<SetupStatus | null>(null)
const searchKey = ref('')
const searchBase = ref('')
const searchBackends = ref<string[]>([])
const webEnabled = ref(false)
const savingSearch = ref(false)
const searchMsg = ref('')
const testing = ref(false)
const testTarget = ref<'llm' | 'search' | 'fetch'>('llm')
const testResult = ref('')

async function fetchSetup() {
  try {
    const r = await fetch('/api/setup')
    if (!r.ok) return
    const s = (await r.json()) as SetupStatus
    setup.value = s
    webEnabled.value = s.webTools?.enabled ?? false
    searchBase.value = s.search?.baseUrl ?? ''
    searchBackends.value = s.search?.backends ?? []
    // 用当前配置回填 LLM 表单：已配置用户再次进入时不该看到一堆空框，
    // 也不能因为「保存搜索」触发 fetchSetup 而覆盖正在编辑的值（仅在空时填）。
    if (!providerId.value && s.llm?.providerId) providerId.value = s.llm.providerId
    if (!baseUrlInput.value) baseUrlInput.value = s.llm?.baseUrl ?? ''
    if (!modelValue.value) modelValue.value = s.llm?.fastModel ?? ''
    if (!deepModel.value) deepModel.value = s.llm?.deepModel ?? ''
  } catch {
    // 状态拿不到不影响本页其它操作
  }
}

async function saveSearch() {
  actionError.value = ''
  searchMsg.value = ''
  savingSearch.value = true
  try {
    const r = await fetch('/api/setup/search', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        apiKey: searchKey.value.trim() || undefined,
        baseUrl: searchBase.value.trim() || undefined,
        backends: searchBackends.value.join(','),
        enabled: webEnabled.value,
      }),
    })
    if (!r.ok) {
      const body = await r.json().catch(() => ({}))
      throw new Error(body.error || `HTTP ${r.status}`)
    }
    searchKey.value = ''
    searchMsg.value = '已保存并热生效'
    await fetchSetup()
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : String(e)
  } finally {
    savingSearch.value = false
  }
}

async function runTest() {
  testing.value = true
  testResult.value = ''
  try {
    const r = await fetch('/api/setup/test', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ target: testTarget.value }),
    })
    const body = await r.json()
    testResult.value = body.ok
      ? `✓ ${body.detail} · ${body.latencyMs}ms`
      : `✗ ${body.detail}`
  } catch (e) {
    testResult.value = '✗ 请求失败'
  } finally {
    testing.value = false
  }
}

// 模型列表：探测成功→只读下拉；失败→可编辑输入（改模型需重启，故只提示不改）
const models = ref<string[]>([])
const modelsReadonly = ref(false)
const modelValue = ref('')
async function fetchModels() {
  try {
    const r = await fetch('/api/setup/models', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        baseUrl: baseUrlInput.value.trim() || undefined,
        apiKey: apiKey.value.trim() || undefined,
      }),
    })
    const body = await r.json()
    models.value = body.models || []
    modelsReadonly.value = models.value.length > 0
    if (!modelValue.value && models.value.length) modelValue.value = models.value[0]
  } catch {
    modelsReadonly.value = false
  }
}

/** 来源页（?from=...）：只接受站内路径，防开放重定向；缺省回主界面。 */
const backTarget = computed(() => {
  const from = route.query.from
  const path = typeof from === 'string' ? from : ''
  return path.startsWith('/') && !path.startsWith('//') && !path.startsWith('/setup')
    ? path
    : '/'
})

/** 来源页显示名（route meta.title），返回链接上高亮，让人一眼看出从哪来。 */
const backLabel = computed(() => {
  try {
    const title = router.resolve(backTarget.value).meta?.title
    return typeof title === 'string' && title ? title : '主界面'
  } catch {
    return '主界面'
  }
})

/** 来源页图标（route meta.icon）；未知回退定位图标。 */
const backIcon = computed(() => {
  try {
    const icon = router.resolve(backTarget.value).meta?.icon
    return typeof icon === 'string' && icon ? icon : '📍'
  } catch {
    return '📍'
  }
})

const backPressed = ref(false)
let pressedTimer: ReturnType<typeof setTimeout> | null = null

/** 按下反馈（Enter/点击）：短暂按下态 160ms。 */
function flashPressed() {
  backPressed.value = true
  if (pressedTimer) clearTimeout(pressedTimer)
  pressedTimer = setTimeout(() => { backPressed.value = false }, 160)
}

/** 离开准备页 = 放弃在这里等 → 通知后端 N 秒后仍未就绪就自动准备（P2-A）。 */
function markDeferred() {
  if (!status.value?.ready) void boot.defer()
}

/** 鼠标点击返回：交给 router-link 原生导航，只补一次 defer。 */
function leaveSetup() {
  flashPressed()
  markDeferred()
}

/** 键盘激活（Enter）：导航到来源页；.prevent 防止原生锚点二次导航。 */
function goBack() {
  flashPressed()
  markDeferred()
  router.push(backTarget.value)
}

const status = computed(() => boot.status)
const bootLoading = computed(() => boot.loading)
const codes = computed(() => (status.value?.watchlist || []).map((w) => w.code))
const activeCount = computed(() => boot.activeWatchlist.length)
const readyCount = computed(() =>
  boot.activeWatchlist.filter((w) => w.klineReady && w.fundamentalsReady).length)

/** 总进度：各阶段 completed / total 汇总（无可比阶段时为 0）。 */
const totalPercent = computed(() => overallPercent(status.value?.phases))

function addCode() {
  const c = newCode.value.trim()
  if (!/^\d{6}$/.test(c)) { actionError.value = '请输入 6 位股票代码'; return }
  if (codes.value.includes(c)) { actionError.value = '已在自选列表中'; return }
  status.value?.watchlist.push({ code: c, name: '', klineReady: false, fundamentalsReady: false, skipped: false })
  newCode.value = ''
  actionError.value = ''
}

function removeCode(code: string) {
  if (!status.value) return
  status.value.watchlist = status.value.watchlist.filter((w) => w.code !== code)
}

async function start() {
  actionError.value = ''
  try {
    await boot.start(codes.value, 1)
    boot.ensurePolling()
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : String(e)
  }
}

async function skip(code: string) {
  actionError.value = ''
  try {
    await boot.skipStock(code)
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : String(e)
  }
}

function enterMain() {
  router.replace(backTarget.value)
}

const checking = ref(false)
const actionMsg = ref('')

/** 幂等「检查并补数据」：与 TUI /setup 同语义——就绪不动、采集中只观察、缺数据才启动。 */
async function checkAndFill() {
  actionError.value = ''
  actionMsg.value = ''
  checking.value = true
  try {
    await boot.fetchStatus()
    const st = boot.status
    if (!st) { actionError.value = '无法连接后端'; return }
    if (st.ready) { actionMsg.value = '数据已就绪，无需补采'; return }
    if (st.stage === 'collecting') {
      actionMsg.value = '正在采集中，进度会自动刷新'
      boot.ensurePolling()
      return
    }
    await boot.start(codes.value, 1)
    actionMsg.value = '已启动补采（已采数据不会重拉）'
    boot.ensurePolling()
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : String(e)
  } finally {
    checking.value = false
  }
}

onMounted(async () => {
  await boot.fetchStatus()
  if (boot.collecting) boot.ensurePolling()
  void fetchSetup()
  void fetchProviders()
  void fetchModels()
})

onBeforeUnmount(() => {
  boot.stopPolling()
  if (pressedTimer) clearTimeout(pressedTimer)
})
</script>

<template>
  <div class="setup">
    <div class="setup-card">
      <router-link :to="backTarget" class="back" :class="{ pressed: backPressed }"
        role="link" tabindex="0"
        :aria-label="'返回' + backLabel + '页面'"
        @click="leaveSetup"
        @keydown.enter.prevent="goBack">← 返回
        <span class="back-icon" :title="backLabel" aria-hidden="true">{{ backIcon }}</span><span class="back-page">{{ backLabel }}</span>
      </router-link>
      <h1>设置与数据准备</h1>
      <p class="lead">
        先确认 LLM 与自选股，系统只采这 {{ activeCount || 10 }} 只的最近一年数据（分钟级）。
        全市场数据会在进入主界面后于后台补齐，不影响单股诊断。
      </p>

      <div class="steps">
        <span class="step" :class="{ ok: status?.llm?.configured }">1. LLM 配置</span>
        <span class="step" :class="{ ok: activeCount > 0 }">2. 自选股</span>
        <span class="step" :class="{ ok: status?.ready }">3. 快速采集</span>
      </div>

      <NCard size="small" class="block">
        <div class="block-head">
          LLM 配置
          <NTag v-if="setup?.llm?.configured" size="small" type="success">已配置</NTag>
          <NTag v-else size="small" type="warning">未配置</NTag>
          <span v-if="setup?.llm?.configured" class="muted">
            {{ setup.llm.providerId || '自定义' }} · 密钥 {{ setup.llm.masked }}
          </span>
        </div>
        <NSelect v-model:value="providerId" size="small" style="margin-bottom:6px"
          :options="providers.map(p => ({ label: p.label, value: p.id }))"
          placeholder="供应商（OpenAI 兼容端点）" @update:value="applyProvider" />
        <div class="add-row">
          <NInput v-model:value="apiKey" type="password" show-password-on="click"
            placeholder="sk-...（本地 Ollama 可留空）" style="flex:1" @keyup.enter="saveKey" />
          <NButton size="small" type="primary" :loading="savingKey" @click="saveKey">保存</NButton>
        </div>
        <NInput v-model:value="baseUrlInput" size="small"
          placeholder="网关地址（可选，默认 https://api.deepseek.com/v1）" style="margin-top:6px" />
        <div v-if="modelsReadonly" style="margin-top:6px">
          <NSelect v-model:value="modelValue" size="small" :options="models.map(m => ({ label: m, value: m }))"
            placeholder="fast 模型（来自网关 /models）" />
        </div>
        <NInput v-else v-model:value="modelValue" size="small" style="margin-top:6px"
          placeholder="fast 模型名（探测失败时可手填）" />
        <NInput v-model:value="deepModel" size="small" style="margin-top:6px"
          placeholder="deep 模型（默认同 fast）" />
        <p class="muted">
          保存后立即生效，写入当前配置（<code>config.toml</code> 或 <code>config.json</code>，权限 600）。
          未配置时对话/诊断会提示「LLM 未配置」，其它功能照常。
        </p>
      </NCard>
      <p v-if="keyMsg" class="ok-msg">{{ keyMsg }}</p>

      <NCard size="small" class="block">
        <div class="block-head">
          联网
          <NTag size="small" :type="setup?.webTools?.enabled ? 'success' : 'default'">
            {{ setup?.webTools?.enabled ? '联网已开启' : '联网已关闭' }}
          </NTag>
          <NTag v-if="setup?.search?.configured" size="small" type="success">
            deepseek 已配置 {{ setup.search.masked }}
          </NTag>
          <NTag v-else size="small">ddg 兜底</NTag>
        </div>
        <div class="add-row" style="align-items:center;gap:8px">
          <span class="muted">启用联网</span>
          <NSwitch v-model:value="webEnabled" size="small" />
        </div>
        <div class="add-row" style="margin-top:6px">
          <NInput v-model:value="searchKey" type="password" show-password-on="click"
            :placeholder="setup?.search?.masked ? `搜索 Key（当前 ${setup.search.masked}，留空不改）` : '搜索 Key（sk-…，可留空）'"
            style="flex:1" />
          <NButton size="small" type="primary" :loading="savingSearch" @click="saveSearch">保存</NButton>
        </div>
        <NInput v-model:value="searchBase" size="small" style="margin-top:6px"
          placeholder="搜索端点（默认 https://api.deepseek.com，站根）" />
        <div style="margin-top:6px">
          <NSelect v-model:value="searchBackends" multiple size="small"
            :options="[{ label: 'deepseek', value: 'deepseek' }, { label: 'ddg', value: 'ddg' }]"
            placeholder="后端链（顺序即优先级）" />
        </div>
        <p v-if="!setup?.search?.configured" class="muted">
          未配置搜索密钥，联网将只走 DDG 兜底。
        </p>
        <div class="add-row" style="margin-top:8px;gap:8px">
          <NSelect v-model:value="testTarget" size="small" style="width:120px"
            :options="[{ label: 'llm', value: 'llm' }, { label: 'search', value: 'search' }, { label: 'fetch', value: 'fetch' }]" />
          <NButton size="small" secondary :loading="testing" @click="runTest">测试连接</NButton>
          <span v-if="testTarget === 'search'" class="muted">测试将产生 1 次计费</span>
        </div>
        <p v-if="testResult" class="muted" style="margin-top:6px">{{ testResult }}</p>
        <p v-if="searchMsg" class="ok-msg">{{ searchMsg }}</p>
      </NCard>

      <NCard size="small" class="block">
        <div class="block-head">自选股（采集范围）</div>
        <div class="chips">
          <NTag v-for="w in status?.watchlist || []" :key="w.code" size="small"
            :type="w.skipped ? 'warning' : (w.klineReady && w.fundamentalsReady ? 'success' : 'default')"
            closable @close="removeCode(w.code)">
            {{ w.name || w.code }} <span class="chip-code">{{ w.code }}</span>
          </NTag>
          <span v-if="!status?.watchlist?.length" class="muted">暂无自选</span>
        </div>
        <div class="add-row">
          <NInput v-model:value="newCode" size="small" placeholder="6 位代码" style="width:120px"
            @keyup.enter="addCode" />
          <NButton size="small" secondary @click="addCode">添加</NButton>
        </div>
      </NCard>

      <NCard v-if="status?.stage === 'collecting' || status?.stage === 'failed'" size="small" class="block">
        <div class="block-head">
          采集进度 <span class="muted">{{ totalPercent }}%</span>
        </div>
        <div class="bar"><div class="bar-in" :style="{ width: totalPercent + '%' }"></div></div>
        <div class="muted">已就绪 {{ readyCount }} / {{ activeCount }} 只（日线 1 年 + 基本面）</div>
        <NButton size="small" secondary :loading="bootLoading" style="margin-top:8px" @click="start">
          {{ status?.stage === 'failed' ? '重试采集' : '重新采集' }}
        </NButton>
      </NCard>

      <NCard v-if="status" size="small" class="block">
        <div class="block-head">逐股状态</div>
        <div v-for="w in status.watchlist" :key="w.code" class="row">
          <span class="row-code">{{ w.code }}</span>
          <span class="row-name">{{ w.name || '—' }}</span>
          <span class="badge" :class="{ ok: w.klineReady }">K线{{ w.klineReady ? '✓' : '…' }}</span>
          <span class="badge" :class="{ ok: w.fundamentalsReady }">基本面{{ w.fundamentalsReady ? '✓' : '…' }}</span>
          <span v-if="w.skipped" class="badge warn">已跳过</span>
          <NButton v-else-if="!w.klineReady || !w.fundamentalsReady" size="tiny" text type="warning"
            @click="skip(w.code)">跳过</NButton>
        </div>
      </NCard>

      <p v-if="status?.error" class="err">{{ status.error }}</p>
      <p v-if="actionError" class="err">{{ actionError }}</p>

      <div class="actions">
        <NButton v-if="status?.ready" type="primary" @click="enterMain">进入主界面</NButton>
        <NButton v-else type="primary" :loading="status?.stage === 'collecting'" @click="start">
          开始准备（自选 × 近 1 年）
        </NButton>
        <NButton size="small" secondary :loading="checking" @click="checkAndFill">检查并补数据</NButton>
        <span v-if="status?.background?.stage === 'running'" class="muted">
          后台全量补数运行中…
        </span>
      </div>
      <p v-if="actionMsg" class="ok-msg">{{ actionMsg }}</p>
    </div>
  </div>
</template>

<style scoped>
.setup { display: flex; justify-content: center; padding: 28px 16px; }
.setup-card { width: 100%; max-width: 720px; }
.back { font-size: 12px; color: var(--text-3); text-decoration: none; display: inline-block; margin-bottom: 10px; transition: transform .12s, opacity .12s, color .12s; }
.back:hover { color: var(--accent); }
.back:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; border-radius: 6px; }
.back.pressed { transform: scale(.96); opacity: .75; }
.back-page {
  color: var(--accent); font-weight: 600;
  background: var(--accent-soft);
  padding: 1px 7px; border-radius: 7px;
}
.back-icon { margin-right: 4px; }
h1 { font-size: 22px; margin: 0 0 8px; letter-spacing: -.01em; }
.lead { color: var(--text-2); font-size: 13px; line-height: 1.7; }
.steps { display: flex; gap: 8px; margin: 16px 0; font-size: 12px; flex-wrap: wrap; }
.step { padding: 3px 10px; border-radius: 999px; background: var(--surface-2); border: 1px solid var(--border); color: var(--text-3); }
.step.ok { background: var(--success-soft); border-color: color-mix(in srgb, var(--success) 30%, transparent); color: var(--success); }
.block { margin-bottom: 14px; }
.block-head { font-weight: 600; margin-bottom: 10px; display: flex; gap: 8px; align-items: baseline; color: var(--text); }
.chips { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; }
.chip-code { color: var(--text-3); font-size: 11px; margin-left: 4px; }
.add-row { display: flex; gap: 8px; }
.bar { height: 6px; background: var(--surface-3); border-radius: 999px; overflow: hidden; margin-bottom: 8px; }
.bar-in { height: 100%; background: var(--accent); transition: width .3s; }
.muted { color: var(--text-3); font-size: 12px; line-height: 1.6; }
.row { display: flex; align-items: center; gap: 10px; padding: 7px 0; border-bottom: 1px solid var(--border); font-size: 13px; }
.row:last-child { border-bottom: none; }
.row-code { font-family: ui-monospace, monospace; color: var(--text-2); }
.row-name { flex: 1; color: var(--text); }
.badge { font-size: 11px; color: var(--text-3); }
.badge.ok { color: var(--success); }
.badge.warn { color: var(--warning); }
.err { color: var(--danger); font-size: 12px; }
.ok-msg { color: var(--success); font-size: 12px; }
.actions { display: flex; align-items: center; gap: 12px; margin-top: 18px; flex-wrap: wrap; }
</style>
