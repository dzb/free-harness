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
import { NButton, NCard, NInput, NTag } from 'naive-ui'
import { overallPercent, useBootStore } from '../stores/boot'

const boot = useBootStore()
const router = useRouter()
const route = useRoute()
const newCode = ref('')
const actionError = ref('')

// LLM 密钥入口（/setup 内配置，保存即热生效）
const apiKey = ref('')
const baseUrlInput = ref('')
const savingKey = ref(false)
const keyMsg = ref('')

async function saveKey() {
  actionError.value = ''
  keyMsg.value = ''
  if (!apiKey.value.trim()) {
    actionError.value = '请输入 API Key'
    return
  }
  savingKey.value = true
  try {
    await boot.saveLlmKey(apiKey.value, baseUrlInput.value)
    apiKey.value = ''
    keyMsg.value = '已保存并生效'
  } catch (e) {
    actionError.value = e instanceof Error ? e.message : String(e)
  } finally {
    savingKey.value = false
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

      <NCard v-if="status && !status.llm.configured" size="small" class="block">
        <div class="block-head">配置 LLM API Key</div>
        <div class="add-row">
          <NInput v-model:value="apiKey" type="password" show-password-on="click"
            placeholder="sk-..." style="flex:1" @keyup.enter="saveKey" />
          <NButton size="small" type="primary" :loading="savingKey" @click="saveKey">保存</NButton>
        </div>
        <NInput v-model:value="baseUrlInput" size="small"
          placeholder="网关地址（可选，默认 https://api.deepseek.com/v1）" style="margin-top:6px" />
        <p class="muted">
          保存后立即生效，写入 <code>~/.free-harness/config.json</code>（权限 600）。
          未配置时诊断/对话不可用。
        </p>
      </NCard>
      <p v-if="keyMsg" class="ok-msg">{{ keyMsg }}</p>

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
.setup { display: flex; justify-content: center; padding: 24px 16px; }
.setup-card { width: 100%; max-width: 640px; }
.back { font-size: 12px; color: #888; text-decoration: none; display: inline-block; margin-bottom: 8px; transition: transform 0.12s, opacity 0.12s; }
.back:hover { color: #d4850a; }
.back:focus-visible { outline: 2px solid #d4850a; outline-offset: 2px; border-radius: 6px; }
.back.pressed { transform: scale(0.96); opacity: 0.75; }
.back-page {
  color: #d4850a; font-weight: 600;
  background: rgba(212, 133, 10, 0.12);
  padding: 1px 6px; border-radius: 8px;
}
.back-icon { margin-right: 4px; }
h1 { font-size: 20px; margin: 0 0 8px; }
.lead { color: #999; font-size: 13px; line-height: 1.6; }
.steps { display: flex; gap: 8px; margin: 14px 0; font-size: 12px; }
.step { padding: 2px 8px; border-radius: 10px; background: #1c1c28; color: #888; }
.step.ok { background: rgba(24, 160, 88, 0.18); color: #18a058; }
.block { margin-bottom: 12px; }
.block-head { font-weight: 600; margin-bottom: 8px; display: flex; gap: 8px; align-items: baseline; }
.chips { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; }
.chip-code { color: #888; font-size: 11px; margin-left: 4px; }
.add-row { display: flex; gap: 8px; }
.bar { height: 8px; background: #1c1c28; border-radius: 4px; overflow: hidden; margin-bottom: 6px; }
.bar-in { height: 100%; background: #d4850a; transition: width 0.3s; }
.muted { color: #888; font-size: 12px; }
.row { display: flex; align-items: center; gap: 10px; padding: 4px 0; border-bottom: 1px dashed #22222e; font-size: 13px; }
.row:last-child { border-bottom: none; }
.row-code { font-family: monospace; color: #aaa; }
.row-name { flex: 1; }
.badge { font-size: 11px; color: #888; }
.badge.ok { color: #18a058; }
.badge.warn { color: #f0a020; }
.err { color: #d03050; font-size: 13px; }
.ok-msg { color: #18a058; font-size: 13px; }
.actions { display: flex; align-items: center; gap: 12px; margin-top: 16px; }
</style>
