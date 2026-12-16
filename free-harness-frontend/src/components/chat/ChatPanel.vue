<template>
  <div class="chat-container">
    <!-- Header -->
    <div class="chat-header">
      <div class="header-left">
        <span class="chat-title">💬 AI 对话</span>
        <NSelect v-if="sessionOptions.length"
          v-model:value="activeSessionId"
          :options="sessionOptions"
          size="small" class="session-select"
          placeholder="选择会话" @update:value="onSessionSwitch"
        />
      </div>
      <div class="header-right">
        <NButton text size="tiny" title="搜索消息（⌘/Ctrl Shift F）" @click="openSearch">🔍</NButton>
        <NButton size="tiny" secondary @click="newSession" :disabled="thinking">＋ 新会话</NButton>
        <NDropdown v-if="activeSessionId" trigger="click"
          :options="sessionMenuOptions" @select="onSessionMenu">
          <NButton text size="tiny" :disabled="thinking" title="会话操作">···</NButton>
        </NDropdown>
      </div>
    </div>

    <!-- Messages -->
    <div class="chat-messages" ref="msgContainer" :class="{ 'chat-messages--intro': showIntro }">
      <div v-for="(m, i) in messages" :key="i" :class="['chat-msg', m.role, { 'chat-msg--hit': highlightIndex === i }]">
        <div class="chat-avatar">{{ m.role === 'user' ? '👤' : '🤖' }}</div>
        <div class="chat-bubble">
          <div class="chat-timestamp">{{ formatTime(m.timestamp) }}</div>

          <!-- 推荐卡片 -->
          <div v-if="m.type === 'recommendations' && m.recommendations?.length" class="rec-cards">
            <div v-for="rec in m.recommendations" :key="rec.code" class="rec-card" @click="quickSend(rec.code)">
              <div class="rec-header">
                <span class="rec-code">{{ rec.code }}</span>
                <span class="rec-name">{{ rec.name }}</span>
                <span class="rec-score">{{ rec.score }}分</span>
              </div>
              <div class="rec-reason">{{ rec.reason }}</div>
              <NButton size="tiny" @click.stop="quickSend(rec.code + '怎么样')">诊股</NButton>
            </div>
          </div>

          <!-- 工具轨迹卡 -->
          <NToolTrace v-if="m.type === 'tool_trace' && m.tools?.length" :tools="m.tools" />

          <!-- 思考块（若有且非空；可折叠） -->
          <details v-if="thinkingText(m)" class="block-thinking">
            <summary>💭 思考过程（{{ thinkingText(m).length }} 字）</summary>
            <div class="thinking-body">{{ thinkingText(m) }}</div>
          </details>

          <!-- 普通文本内容（被编辑的消息隐藏正文） -->
          <div v-if="m.content && editingIndex !== i" class="chat-content" v-html="renderMarkdown(m.content)" />

          <!-- HITL 审批卡 -->
          <NApprovalCard
            v-if="m.type === 'approval' && m.approval && !m.resolved"
            v-bind="m.approval"
            @stream-start="onApprovalStreamStart(m)"
            @stream-event="(ev: Record<string, any>) => onApprovalStreamEvent(m, ev)"
            @responded="(payload: Record<string, any>) => onApprovalResponded(m, payload)"
          />

          <!-- 消息操作（assistant：复制/重新生成；user：编辑重发） -->
          <div v-if="m.role === 'assistant' && m.content" class="msg-actions">
            <span v-if="m.usage && m.usage.prompt > 0" class="usage-info">
              ⚡ {{ cachePct(m.usage) }} · {{ fmtTokens(m.usage.prompt + m.usage.completion) }} tok
            </span>
            <NButton text size="tiny" @click="copyMessage(m)">📋 复制</NButton>
            <NButton
              v-if="i === messages.length - 1 && canRegenerate"
              text size="tiny" @click="regenerate"
            >🔄 重新生成</NButton>
          </div>
          <div v-if="m.role === 'user' && i > 0 && !thinking && editingIndex === null" class="msg-actions">
            <NButton text size="tiny" @click="startEdit(i, m)">✏️ 编辑</NButton>
          </div>
          <div v-if="editingIndex === i" class="edit-box">
            <NInput v-model:value="editText" type="textarea" :autosize="{minRows:2,maxRows:6}" :maxlength="500" />
            <div class="edit-actions">
              <NButton size="tiny" @click="cancelEdit">取消</NButton>
              <NButton size="tiny" type="primary" :disabled="!editText.trim()" @click="submitEdit(i)">重发</NButton>
            </div>
          </div>
        </div>
      </div>

      <!-- Typing indicator -->
      <div v-if="thinking && !diagProgress.active" class="chat-msg assistant">
        <div class="chat-avatar">🤖</div>
        <div class="chat-bubble thinking">
          <span class="dot">●</span><span class="dot">●</span><span class="dot">●</span>
          <span class="thinking-text">AI思考中...</span>
        </div>
      </div>

      <!-- 首轮欢迎：把开场白居中，并给出可直接点的入口 -->
      <div v-if="showIntro" class="intro-actions">
        <NButton size="small" @click="quickSend('茅台怎么样')">茅台怎么样</NButton>
        <NButton size="small" @click="quickSend('帮我设置投资画像')">设置画像</NButton>
        <NButton size="small" @click="quickSend('推荐股票')">推荐股票</NButton>
      </div>

      <!-- Empty state -->
      <div v-if="!messages.length && !thinking && !diagProgress.active" class="chat-empty">
        <div class="empty-icon">💬</div>
        <div class="empty-title">开始对话</div>
        <div class="empty-desc">可以问我关于股票的任何问题</div>
        <div class="quick-actions">
          <NButton size="small" @click="quickSend('茅台怎么样')">茅台怎么样</NButton>
          <NButton size="small" @click="quickSend('帮我设置投资画像')">设置画像</NButton>
          <NButton size="small" @click="quickSend('推荐股票')">推荐股票</NButton>
        </div>
      </div>
    </div>

    <!-- 诊断进度条（独立于对话消息） -->
    <div v-if="diagProgress.active" class="diag-progress-bar">
      <div class="progress-header">
        <span class="progress-icon">🔍</span>
        <span class="progress-status">{{ diagProgress.status || '诊断中...' }}</span>
        <span class="progress-percent">{{ diagProgress.percent }}%</span>
      </div>
      <div class="progress-track">
        <div class="progress-fill" :style="{ width: diagProgress.percent + '%' }"></div>
      </div>
      <div v-if="diagProgress.analysts.length" class="progress-analysts">
        <div v-for="a in diagProgress.analysts" :key="a.name" :class="['pa-item', a.status]">
          <span>{{ a.status === 'done' ? '✅' : a.status === 'running' ? '⏳' : '⏸️' }}</span>
          <span>{{ a.label }}</span>
        </div>
      </div>
    </div>

    <!-- 当前会话目标（单槽；模型/用户都可更新） -->
    <div v-if="goal" class="goal-bar">
      <div class="goal-main">
        <span class="goal-icon">🎯</span>
        <div class="goal-text">
          <div class="goal-objective">{{ goal.objective }}</div>
          <div v-if="goal.progress" class="goal-sub">进度：{{ goal.progress }}</div>
          <div v-if="goal.nextStep" class="goal-sub">下一步：{{ goal.nextStep }}</div>
        </div>
        <NTag size="tiny" :type="goalTagType(goal.status)">{{ goalStatusLabel(goal.status) }}</NTag>
        <NButton
          v-if="goal.status === 'pursuing'"
          text size="tiny" :disabled="thinking" @click="advanceGoal"
        >推进</NButton>
        <NButton
          v-if="goal.status !== 'achieved' && goal.status !== 'abandoned'"
          text size="tiny" @click="toggleGoal"
        >{{ goal.status === 'pursuing' ? '暂停' : '继续' }}</NButton>
        <NButton text size="tiny" @click="clearGoal">清除</NButton>
      </div>
    </div>

    <!-- Input area -->
    <div class="chat-input-area" @dragover.prevent @drop.prevent="onDrop">
      <div class="input-toolbar">
        <NButton text size="tiny" @click="showExamples = !showExamples">💡 示例</NButton>
        <span class="char-count" :class="{ warn: inputText.length > 500 }">{{ inputText.length }}/500</span>
      </div>
      <!-- 待发附件 chips -->
      <div v-if="pendingFiles.length" class="att-chips">
        <NTag v-for="(f, i) in pendingFiles" :key="i" size="small" closable @close="removePending(i)">
          <img v-if="isImageFile(f)" :src="previewFor(f)" class="att-thumb" alt="" />
          {{ isImageFile(f) ? '🖼' : '📄' }} {{ f.name }}
        </NTag>
      </div>
      <div class="input-row" @paste="onPaste">
        <NInput
          v-model:value="inputText"
          type="textarea"
          :autosize="{minRows:1,maxRows:4}"
          :placeholder="thinking ? '运行中，可输入插话（下一轮生效）' : '输入消息... 支持股票名称/代码、画像引导、推荐请求'"
          @keydown.enter.exact.prevent="thinking ? steerCurrent() : sendMessage()"
          :maxlength="500"
        />
        <NButton v-if="!thinking" text size="tiny" class="att-btn"
          title="附件（报告/截图/文本）" @click="fileInput?.click()">📎</NButton>
        <input v-if="!thinking" ref="fileInput" type="file" multiple hidden
          accept="image/*,.pdf,.docx,.txt,.md,.csv,.json,.html,.htm"
          @change="onFilePick($event)" />
        <NButton v-if="!thinking" text size="tiny" class="att-btn"
          title="拍照/从相册选择（手机）" @click="cameraInput?.click()">📷</NButton>
        <input v-if="!thinking" ref="cameraInput" type="file" accept="image/*"
          capture="environment" hidden @change="onFilePick($event)" />
        <NButton v-if="!thinking" text size="tiny" class="att-btn"
          :disabled="!speechSupported" :title="speechSupported ? '语音输入（浏览器识别，中文）' : '当前浏览器不支持语音识别'"
          @click="toggleDictation">{{ dictating ? '⏹' : '🎤' }}</NButton>
        <NButton
          v-if="thinking"
          secondary size="small" class="steer-btn"
          :disabled="!inputText.trim() || pendingFiles.length > 0"
          title="插话：把补充要求送进当前回答，不新起一轮"
          @click="steerCurrent()"
        >💬 插话</NButton>
        <NButton
          v-if="thinking"
          secondary size="small" class="queue-btn"
          :disabled="!inputText.trim() || pendingFiles.length > 0 || !!queuedChat"
          title="排队：当前回答结束后自动发送"
          @click="queueCurrent()"
        >⏳ 排队</NButton>
        <NButton
          :type="thinking ? 'warning' : 'primary'"
          @click="thinking ? stopWaiting() : sendMessage()"
          :disabled="!thinking && ((!inputText.trim() && !pendingFiles.length) || diagProgress.active)"
          size="small" class="send-btn"
        >
          {{ thinking ? '⏹ 停止' : '发送' }}
        </NButton>
      </div>
      <div v-if="showExamples" class="example-prompts">
        <span class="example-label">示例:</span>
        <NTag v-for="ex in examplePrompts" :key="ex" size="small" @click="quickSend(ex)" style="cursor:pointer">{{ ex }}</NTag>
      </div>
    </div>

    <NModal v-model:show="searchOpen" preset="card" title="搜索消息" style="max-width:640px" :auto-focus="false">
      <div class="search-row">
        <NInput v-model:value="searchQuery" size="small" clearable
          placeholder="输入关键词，搜索当前账户所有会话（含工具结果摘要）"
          @keyup.enter="runSearch" />
        <NButton size="small" type="primary" :loading="searchBusy" :disabled="!searchQuery.trim()"
          @click="runSearch">搜索</NButton>
      </div>
      <p class="search-hint">跨会话线性搜索，最多 30 条；点击结果跳到对应消息。</p>
      <p v-if="searchError" class="search-error">{{ searchError }}</p>
      <div v-if="searchResults.length" class="search-results">
        <button v-for="(h, i) in searchResults" :key="i" type="button" class="search-hit"
          @click="gotoSearchHit(h)">
          <div class="search-hit-head">
            <span class="search-role">{{ h.role === 'user' ? '用户' : '助手' }}</span>
            <span class="search-title">{{ h.sessionTitle || h.sessionId }}</span>
            <span class="search-time">{{ h.timestamp || '' }}</span>
          </div>
          <div class="search-snippet">{{ h.snippet }}</div>
        </button>
      </div>
      <p v-else-if="searchQuery && !searchBusy && !searchError" class="search-empty">无命中</p>
    </NModal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, nextTick, onMounted, onBeforeUnmount, watch } from 'vue'
import { formatDiagText, normalizeDiagView, parseChatEvent, parseDiagEvent, type ChatStreamEvent } from '../../utils/diagnosisFormat'
import { NInput, NButton, NTag, NSelect, NDropdown, NModal, useMessage } from 'naive-ui'
import { marked } from 'marked'
import DOMPurify from 'dompurify'
import { useUiStore } from '../../stores/ui'
import { useAccountStore } from '../../stores/account'
import NToolTrace from '../agent/NToolTrace.vue'
import NApprovalCard from '../agent/NApprovalCard.vue'

interface ToolUseItem {
  tool: string
  argsSummary: string
  resultSummary: string
  elapsedMs: number
  isError?: boolean
}

interface LlmUsageInfo { prompt: number; cacheHit: number; completion: number }

interface BlockItem {
  index: number
  blockType: 'text' | 'thinking' | 'tool_use' | 'tool_result'
  text?: string
  tool?: string
  argsSummary?: string
  summary?: string
  elapsedMs?: number
}

interface HistoryMessage {
  role: string
  content: string
  timestamp: number
  blocks?: Array<{
    type?: string
    text?: string
    thinking?: string
    name?: string
    argsSummary?: string
    summary?: string
  }>
}

/** 历史 API → 聊天消息：把持久化的 blocks 还原为工具轨迹卡（刷新后不丢工具过程）。 */
function restoreChatMessage(m: HistoryMessage): ChatMsg {
  const blocks: BlockItem[] = (m.blocks || []).flatMap((b, index) => {
    const blockType = b.type as BlockItem['blockType']
    if (!['text', 'thinking', 'tool_use', 'tool_result'].includes(blockType)) return []
    return [{
      index,
      blockType,
      text: b.type === 'thinking' ? b.thinking : b.text,
      tool: b.name,
      argsSummary: b.argsSummary,
      summary: b.summary,
      elapsedMs: 0,
    }]
  })
  const tools = blocks
    .filter((b) => b.blockType === 'tool_result')
    .map((b) => ({
      tool: b.tool || '',
      argsSummary: '',
      resultSummary: b.summary || '',
      elapsedMs: -1,
    }))
  return {
    role: m.role === 'user' ? 'user' : 'assistant',
    content: m.content || '',
    timestamp: m.timestamp || Date.now(),
    blocks: blocks.length ? blocks : undefined,
    type: tools.length ? 'tool_trace' : undefined,
    tools: tools.length ? tools : undefined,
  }
}

interface GoalView {
  id: string
  objective: string
  successCriteria?: string
  status: string
  progress?: string
  nextStep?: string
  lastResult?: string
  statusReason?: string
}

interface ChatMsg {
  role: 'user' | 'assistant'
  content: string
  timestamp: number
  usage?: LlmUsageInfo
  /** block delta：结构化块序列（思考/工具/正文分离渲染） */
  blocks?: BlockItem[]
  type?: 'text' | 'recommendations' | 'tool_trace' | 'approval'
  recommendations?: { code: string; name: string; score: number; reason: string }[]
  tools?: ToolUseItem[]
  approval?: {
    sessionId: string
    userId?: string
    accountId?: string
    batchId?: string
    cards?: Array<{
      callId?: string
      toolCallId?: string
      toolName: string
      title?: string
      summary?: string
      argsJson?: string
      toolArgsJson?: string
      reason?: string
      alwaysAsk?: boolean
    }>
    toolCallId?: string
    toolName?: string
    toolArgsJson?: string
  }
  resolved?: boolean
}

interface DiagProgress {
  active: boolean
  code: string
  percent: number
  status: string
  analysts: { name: string; label: string; status: string }[]
}

const messages = ref<ChatMsg[]>([])
const inputText = ref('')
const thinking = ref(false)
const goal = ref<GoalView | null>(null)
const queuedChat = ref<{ queueId: string; sid: string; text: string; placeholder: ChatMsg } | null>(null)
let queuePollTimer: ReturnType<typeof setInterval> | null = null
// 停止等待：关闭 SSE（服务端任务不受影响，结果照常落会话历史，刷新可恢复）
const chatAbortController = ref<AbortController | null>(null)

// ── 多会话模型（chat-demo 第二批 2/3）──
// sessionId（旧键 chat_session）= 浏览器侧稳定用户 id（保持既有数据连续性）；
// activeSessionId = 后端会话 id（sess_xxx），服务端 create/switch 生命周期管理
interface SessionInfo {
  sessionId: string
  messageCount: number
  preview: string
  title?: string | null
  lastActiveAt?: string
}
const sessions = ref<SessionInfo[]>([])
const activeSessionId = ref(localStorage.getItem('chat_session_id') || '')
interface SearchHit {
  sessionId: string; sessionTitle?: string; role: string
  messageIndex: number; timestamp?: string; snippet: string
}
const searchOpen = ref(false)
const searchQuery = ref('')
const searchResults = ref<SearchHit[]>([])
const searchBusy = ref(false)
const searchError = ref('')
const highlightIndex = ref(-1)
const sessionOptions = computed(() => sessions.value.map(s => ({
  label: (s.title || s.preview || '（新会话）') + ` · ${s.messageCount}条`,
  value: s.sessionId,
})))
/** 只有开场白时把内容居中，避免顶部一小段 + 大片空白。 */
const showIntro = computed(() =>
  messages.value.length === 1 && messages.value[0]?.role === 'assistant' && !thinking.value)
const sessionMenuOptions = computed(() => [
  { label: '重命名', key: 'rename' },
  { label: '导出 Markdown', key: 'export-md', disabled: !messages.value.length },
  { label: '导出 JSON', key: 'export-json', disabled: !messages.value.length },
  { label: '清空消息', key: 'clear', disabled: !messages.value.length },
  { label: '删除会话', key: 'delete' },
])
function onSessionMenu(key: string) {
  if (key === 'rename') renameSession()
  else if (key === 'export-md') exportChat('md')
  else if (key === 'export-json') exportChat('json')
  else if (key === 'clear') clearHistory()
  else if (key === 'delete') deleteSession(activeSessionId.value)
}
// 会话 id 此前只读不写 — 刷新即丢、全挤 default；生成即持久化（审计 B3）
const sessionId = ref(localStorage.getItem('chat_session')
  || 'web-' + Math.random().toString(36).slice(2, 10))
if (sessionId.value && !localStorage.getItem('chat_session')) {
  localStorage.setItem('chat_session', sessionId.value)
}
const msgContainer = ref<HTMLElement>()
const showExamples = ref(false)
const uiStore = useUiStore()
const accountStore = useAccountStore()
const messageApi = useMessage()
function accountQuery(): string {
  return `accountId=${encodeURIComponent(accountStore.activeId)}`
}

const diagProgress = reactive<DiagProgress>({
  active: false,
  code: '',
  percent: 0,
  status: '',
  analysts: [],
})

// LLM 错误条件 → 场景文案（condition 由后端统一分类——回答场景措辞）
const ERROR_CONDITION_TEXT: Record<string, string> = {
  unauthorized: '鉴权失败（API Key 无效或过期）',
  'insufficient-balance': '余额不足，请充值后重试',
  'too-large': '请求体积超限',
  'rate-limited': '触发限流，请稍后重试',
  'server-busy': '服务繁忙，请稍后重试',
  busy: '上一条消息还在处理中，请稍候或先停止',
  network: '网络异常，请检查连接',
  other: '请求失败',
}

const examplePrompts = [
  '茅台怎么样', '宁德时代怎么样', '招商银行怎么样',
  '帮我设置投资画像', '推荐股票', '推荐消费股'
]

// ── 附件（chat-demo 场景：发分析报告 / 发行情截图与 agent 讨论）──
const pendingFiles = ref<File[]>([])
const cameraInput = ref<HTMLInputElement | null>(null)
const pendingPreviews = new Map<File, string>()
const SpeechRecognitionCtor: any = (window as any).SpeechRecognition
  || (window as any).webkitSpeechRecognition
const speechSupported = ref(typeof SpeechRecognitionCtor === 'function')
const dictating = ref(false)
let recognition: any = null
const fileInput = ref<HTMLInputElement | null>(null)
const MAX_FILE_BYTES = 4.5 * 1024 * 1024

function isImageFile(f: File) {
  return f.type.startsWith('image/')
}

/** 待发图片缩略图（同一 File 只创建一次 object URL，移除/发送时释放）。 */
function previewFor(f: File) {
  if (!isImageFile(f)) return ''
  let url = pendingPreviews.get(f)
  if (!url) {
    url = URL.createObjectURL(f)
    pendingPreviews.set(f, url)
  }
  return url
}

function removePending(i: number) {
  const f = pendingFiles.value[i]
  if (!f) return
  const url = pendingPreviews.get(f)
  if (url) URL.revokeObjectURL(url)
  pendingPreviews.delete(f)
  pendingFiles.value.splice(i, 1)
}

function clearPending() {
  for (const url of pendingPreviews.values()) URL.revokeObjectURL(url)
  pendingPreviews.clear()
  pendingFiles.value = []
}

function onFilePick(e: Event) {
  const input = e.target as HTMLInputElement
  addFiles(input.files)
  input.value = ''
}

function addFiles(files: FileList | File[] | null) {
  if (!files) return
  for (const f of Array.from(files)) {
    if (f.size > MAX_FILE_BYTES) { messageApi.warning(`${f.name} 超过 4.5MB 上限，已跳过`); continue }
    if (isImageFile(f)
      && pendingFiles.value.filter(x => isImageFile(x)).length >= 3) {
      messageApi.warning('一次最多带 3 张图片')
      continue
    }
    pendingFiles.value.push(f)
  }
}

function toggleDictation() {
  if (!speechSupported.value) {
    messageApi.warning('当前浏览器不支持语音识别，请改用文字或图片')
    return
  }
  if (dictating.value) {
    try { recognition?.stop() } catch { /* ignore */ }
    dictating.value = false
    return
  }
  try {
    if (!recognition) {
      recognition = new SpeechRecognitionCtor()
      recognition.lang = 'zh-CN'
      recognition.interimResults = false
      recognition.continuous = false
      recognition.onresult = (event: any) => {
        let text = ''
        for (let i = event.resultIndex; i < event.results.length; i++) {
          if (event.results[i].isFinal) text += event.results[i][0].transcript
        }
        if (text) {
          inputText.value = ((inputText.value ? inputText.value + ' ' : '') + text).slice(0, 500)
        }
      }
      recognition.onerror = (event: any) => {
        dictating.value = false
        messageApi.warning('语音识别失败：' + (event?.error || '未知原因'))
      }
      recognition.onend = () => { dictating.value = false }
    }
    dictating.value = true
    recognition.start()
  } catch {
    dictating.value = false
    messageApi.warning('语音识别启动失败，请重试或改用文字')
  }
}

function onPaste(e: ClipboardEvent) {
  const files = e.clipboardData?.files
  if (files && files.length) { e.preventDefault(); addFiles(files) }
}

function onDrop(e: DragEvent) {
  if (e.dataTransfer?.files?.length) addFiles(e.dataTransfer.files)
}

function fileToDataUrl(f: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const r = new FileReader()
    r.onload = () => resolve(String(r.result))
    r.onerror = () => reject(new Error(`读取 ${f.name} 失败`))
    r.readAsDataURL(f)
  })
}

/** 待发附件上传（base64 JSON；服务端存 sessions/attachments/{userId}/）。 */
async function uploadPending(): Promise<{ id: string; name: string }[]> {
  const out: { id: string; name: string }[] = []
  for (const f of pendingFiles.value) {
    const dataUrl = await fileToDataUrl(f)
    const res = await fetch('/api/chat/attachment', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: sessionId.value, name: f.name, mime: f.type, base64: dataUrl }),
    })
    if (!res.ok) throw new Error(`上传失败 ${f.name}: ${await res.text()}`)
    const d = await res.json()
    out.push({ id: d.attachmentId, name: d.name })
  }
  return out
}

const GREETING = '你好！我是智能选股助手 🤖\n\n可以帮你：\n• 📊 诊断股票（输入名称或代码）\n• 👤 设置投资画像（说"设置画像"）\n• 🎯 推荐股票（说"推荐股票"）\n\n试试问我「茅台怎么样」'

let diagEventSource: EventSource | null = null

// 页面是路由级卸载（非 keep-alive）— 离开时必须关掉在途 SSE，
// 否则连接与 onmessage 回调继续向已销毁实例写入（审计 A2）
onBeforeUnmount(() => {
  window.removeEventListener('fh-message-search', openSearch)
  if (diagEventSource) { diagEventSource.close(); diagEventSource = null }
  chatAbortController.value?.abort()
  chatAbortController.value = null
  if (recognition && dictating.value) { try { recognition.stop() } catch { /* ignore */ } }
  clearPending()
  stopQueuePoll()
})

let accountWatchReady = false
onMounted(async () => {
  window.addEventListener('fh-message-search', openSearch)
  // 历史恢复（对标 chat-demo 会话持久化）：后端 sessions/*.json 有落盘真源
  await restoreHistory()
  void loadGoal()
  if (!messages.value.length) pushGreeting()
  accountWatchReady = true
  // F3：跨视图"问 Agent"上下文——预填输入框（用户确认后发送）
  if (uiStore.chatDraft) {
    inputText.value = uiStore.chatDraft
    uiStore.setChatDraft('')
  }
})

// 账户级独立会话：切账号即加载该账号的 current session，而不是发送时清空兜底。
watch(() => accountStore.activeId, async (id, old) => {
  if (!accountWatchReady || !old || id === old) return
  if (thinking.value) {
    chatAbortController.value?.abort()
    chatAbortController.value = null
    thinking.value = false
  }
  resetQueueLocal()
  activeSessionId.value = ''
  localStorage.removeItem('chat_session_id')
  messages.value = []
  sessions.value = []
  await restoreHistory()
  if (!messages.value.length) pushGreeting()
  messageApi.info('已切换账号，加载该账号的独立会话')
})

/** 刷新后从后端恢复：会话列表 + 当前会话消息流；失败静默（保持欢迎页）。 */
async function restoreHistory() {
  try {
    messages.value = []
    sessions.value = []
    const res = await fetch(`/api/chat/history?userId=${encodeURIComponent(sessionId.value)}&${accountQuery()}`)
    if (!res.ok) return
    const data = await res.json()
    sessions.value = (data.sessions || []) as SessionInfo[]
    if (data.current) {
      activeSessionId.value = data.current
      localStorage.setItem('chat_session_id', data.current)
    } else {
      activeSessionId.value = ''
      localStorage.removeItem('chat_session_id')
    }
    const history = (data.messages || []) as HistoryMessage[]
    for (const m of history) {
      if (!m.content && !m.blocks?.length) continue
      messages.value.push(restoreChatMessage(m))
    }
    if (history.length) scrollDown()
    await restorePendingApproval(data.current)
    await restoreChatStatus(data.current)
  } catch { /* 后端不可达时保持空会话 */ }
}

/** 刷新/重启后恢复未决审批卡（后端已持久化完整挂起态，可直接续跑）。 */
async function restorePendingApproval(sid?: string) {
  if (!sid) return
  try {
    const res = await fetch(`/api/chat/hitl/pending?sessionId=${encodeURIComponent(sid)}`
      + `&userId=${encodeURIComponent(sessionId.value)}&${accountQuery()}`)
    if (!res.ok) {
      if (res.status === 403) {
        messageApi.warning('审批卡需要本机访问或 admin token；请使用本机或带鉴权的反向代理')
      }
      return
    }
    const data = await res.json()
    const pending = (data.pending || []) as any[]
    if (!pending.length) return
    const batch = pending[0]
    const cards = (batch.calls || [])
      .filter((c: any) => !c.decided)
      .map((c: any) => ({
        callId: c.toolCallId,
        toolCallId: c.toolCallId,
        toolName: c.toolName,
        title: c.title || c.toolName,
        summary: c.summary,
        argsJson: c.toolArgsJson,
        toolArgsJson: c.toolArgsJson,
        reason: c.reason,
        alwaysAsk: c.alwaysAsk === true,
      }))
    if (!cards.length) return
    const degraded = batch.degraded === true
    messages.value.push({
      role: 'assistant',
      content: degraded
        ? `⏸ 有 ${cards.length} 个工具调用待批准（服务重启后执行上下文已丢失，只能拒绝或重新发起）。`
        : `⏸ 有 ${cards.length} 个工具调用待你批准（服务重启后已恢复）。`,
      timestamp: Date.now(),
      type: 'approval',
      approval: {
        sessionId: sid,
        userId: sessionId.value,
        accountId: accountStore.activeId,
        batchId: batch.batchId,
        cards,
      },
    })
    scrollDown()
  } catch { /* 后端不可达时忽略 */ }
}

/** 刷新/重进页面：服务端仍在跑时恢复“停止”入口，避免孤儿 run 只能等 15 分钟。 */
async function restoreChatStatus(sid?: string) {
  if (!sid) return
  try {
    const res = await fetch(`/api/chat/status?sessionId=${encodeURIComponent(sid)}`
      + `&userId=${encodeURIComponent(sessionId.value)}&${accountQuery()}`)
    if (!res.ok) return
    const data = await res.json()
    if (!data.busy || thinking.value) return
    thinking.value = true
    const last = messages.value[messages.value.length - 1]
    if (!last || last.role !== 'assistant' || last.content || last.type) {
      messages.value.push(reactive({ role: 'assistant', content: '', timestamp: Date.now() }))
    }
    scrollDown()
  } catch { /* 状态不可达时保持空闲视图 */ }
}

const GOAL_STATUS_TEXT: Record<string, string> = {
  pursuing: '进行中', paused: '已暂停', blocked: '受阻',
  achieved: '已达成', abandoned: '已放弃',
}

function goalStatusLabel(status: string) {
  return GOAL_STATUS_TEXT[status] || status
}

function goalTagType(status: string): 'success' | 'warning' | 'error' | 'info' | 'default' {
  if (status === 'achieved') return 'success'
  if (status === 'blocked' || status === 'abandoned') return 'error'
  if (status === 'paused') return 'warning'
  return 'info'
}

async function loadGoal() {
  const sid = activeSessionId.value
  if (!sid) { goal.value = null; return }
  try {
    const res = await fetch(`/api/goals?sessionId=${encodeURIComponent(sid)}`
      + `&userId=${encodeURIComponent(sessionId.value)}&accountId=${encodeURIComponent(accountStore.activeId)}`)
    if (!res.ok) return
    const data = await res.json()
    goal.value = data.goal || null
  } catch { /* 目标接口不可用时不影响对话 */ }
}

/** 用户显式点「推进」：发一条带目标上下文的普通消息，不绕过准入/停止。 */
function advanceGoal() {
  if (thinking.value || !goal.value) return
  if (inputText.value.trim()) {
    messageApi.info('请先发送或清空当前草稿，再推进目标')
    return
  }
  inputText.value = '继续推进当前目标：先检查进度和下一步，再执行下一步；完成后更新目标状态。'
  void sendMessage()
}

async function toggleGoal() {
  if (!goal.value || !activeSessionId.value) return
  const next = goal.value.status === 'pursuing' ? 'paused' : 'pursuing'
  try {
    const res = await fetch('/api/goals/update', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        sessionId: activeSessionId.value,
        status: next,
        userId: sessionId.value,
        accountId: accountStore.activeId,
        reason: next === 'paused' ? '用户暂停' : '用户恢复',
      }),
    })
    const data = await res.json().catch(() => ({}))
    if (!res.ok) { messageApi.warning('目标状态更新失败：' + (data.error || `HTTP ${res.status}`)); return }
    goal.value = data.goal || goal.value
    messageApi.success(next === 'paused' ? '目标已暂停' : '目标已恢复')
  } catch { messageApi.warning('目标状态更新失败（网络）') }
}

async function clearGoal() {
  if (!goal.value || !activeSessionId.value) return
  if (!confirm('清除当前会话目标？进度与下一步也会一并删除。')) return
  try {
    const res = await fetch(`/api/goals?sessionId=${encodeURIComponent(activeSessionId.value)}`
      + `&userId=${encodeURIComponent(sessionId.value)}&accountId=${encodeURIComponent(accountStore.activeId)}`,
      { method: 'DELETE' })
    if (!res.ok) { messageApi.warning('清除目标失败：' + (await res.text())); return }
    goal.value = null
    messageApi.success('目标已清除')
  } catch { messageApi.warning('清除目标失败（网络）') }
}

watch(activeSessionId, () => { void loadGoal() })

function openSearch() {
  searchOpen.value = true
  searchError.value = ''
}

async function runSearch() {
  const q = searchQuery.value.trim()
  if (!q) return
  searchBusy.value = true
  searchError.value = ''
  try {
    const params = new URLSearchParams({
      q, userId: sessionId.value, accountId: accountStore.activeId, limit: '30',
    })
    const r = await fetch('/api/chat/search?' + params.toString())
    const data = await r.json().catch(() => ({}))
    if (!r.ok) throw new Error(data.error || `HTTP ${r.status}`)
    searchResults.value = (data.hits || []) as SearchHit[]
  } catch (e) {
    searchError.value = e instanceof Error ? e.message : String(e)
    searchResults.value = []
  } finally { searchBusy.value = false }
}

async function gotoSearchHit(h: SearchHit) {
  searchOpen.value = false
  if (h.sessionId !== activeSessionId.value) {
    await onSessionSwitch(h.sessionId)
    await nextTick()
  }
  const ts = h.timestamp ? Date.parse(h.timestamp) : NaN
  let idx = Number.isFinite(ts)
    ? messages.value.findIndex(m => m.role === h.role && Math.abs(m.timestamp - ts) < 1000)
    : -1
  if (idx < 0) idx = h.messageIndex
  if (idx < 0 || idx >= messages.value.length) return
  highlightIndex.value = idx
  await nextTick()
  const el = msgContainer.value?.querySelectorAll('.chat-msg')[idx] as HTMLElement | undefined
  el?.scrollIntoView({ block: 'center', behavior: 'smooth' })
  setTimeout(() => { highlightIndex.value = -1 }, 2500)
}

/** 刷新会话列表并同步当前会话 id（首条消息后服务端才建会话）。 */
async function refreshSessions() {
  try {
    const res = await fetch(`/api/chat/history?userId=${encodeURIComponent(sessionId.value)}&${accountQuery()}`)
    if (!res.ok) return
    const data = await res.json()
    sessions.value = (data.sessions || []) as SessionInfo[]
    if (data.current && data.current !== activeSessionId.value) {
      activeSessionId.value = data.current
      localStorage.setItem('chat_session_id', data.current)
    }
  } catch { /* 忽略 */ }
}

/** 切换会话：后端 switch（带归属校验）→ 载入该会话消息流。 */
async function onSessionSwitch(sid: string) {
  if (thinking.value || sid === activeSessionId.value) return
  try {
    const res = await fetch(`/api/chat/session/switch?userId=${encodeURIComponent(sessionId.value)}&${accountQuery()}&sessionId=${encodeURIComponent(sid)}`, { method: 'POST' })
    if (!res.ok) { messageApi.warning('切换失败：' + (await res.text())); return }
    const data = await res.json()
    resetQueueLocal()
    activeSessionId.value = data.sessionId
    localStorage.setItem('chat_session_id', data.sessionId)
    messages.value = ((data.messages || []) as HistoryMessage[])
      .filter((m) => m.content || m.blocks?.length)
      .map(restoreChatMessage)
    if (!messages.value.length) pushGreeting()
    scrollDown()
    await restoreChatStatus(data.sessionId)
  } catch { messageApi.warning('切换失败（网络）') }
}

// ── 消息编辑重发（chat-demo 第二批 3/3）──
const editingIndex = ref<number | null>(null)
const editText = ref('')

function startEdit(i: number, m: ChatMsg) {
  editingIndex.value = i
  editText.value = m.content
}

function cancelEdit() {
  editingIndex.value = null
  editText.value = ''
}

/** 编辑重发：服务端从该消息起截断（同断真源）→ 本地截断 → 按新文本走发送流。 */
async function submitEdit(i: number) {
  const text = editText.value.trim()
  if (!text || thinking.value || editingIndex.value === null) return
  try {
    const target = messages.value[i]
    const params = new URLSearchParams({
      sessionId: activeSessionId.value,
      userId: sessionId.value,
      accountId: accountStore.activeId,
      index: String(i),
      content: target?.content || '',
    })
    const res = await fetch(`/api/chat/session/truncate?${params.toString()}`, { method: 'POST' })
    if (!res.ok) {
      const detail = await res.json().catch(() => ({}))
      messageApi.warning('截断失败：' + (detail.error || `HTTP ${res.status}`))
      return
    }
    const data = await res.json().catch(() => ({}))
    if (data.persisted === false) {
      // 服务端已回滚内存：不得继续本地截断或发送，否则前后端历史分叉。
      messageApi.warning('截断未落盘：已保留原消息，请重试')
      return
    }
  } catch { messageApi.warning('截断失败（网络）'); return }
  editingIndex.value = null
  editText.value = ''
  messages.value.splice(i)   // 本地同断（含被编辑消息）
  const userMsg: ChatMsg = { role: 'user', content: text, timestamp: Date.now() }
  messages.value.push(userMsg)
  // reactive：SSE 回调在 push 之后还会持续改这个对象——必须走响应式代理，
  // 否则流式增量/工具轨迹不会实时渲染（组件测试抓到的真实 bug）
  const assistantMsg: ChatMsg = reactive({ role: 'assistant', content: '', timestamp: Date.now() })
  messages.value.push(assistantMsg)
  thinking.value = true
  scrollDown()
  const ok = await chatViaStream(text, assistantMsg)
  if (!ok) {
    // 服务端已截断旧分支；至少把用户编辑文本放回输入框。
    inputText.value = text
    messageApi.warning('重发未完成，编辑内容已放回输入框')
  }
}

function pushGreeting() {
  messages.value.push({
    role: 'assistant',
    content: GREETING,
    timestamp: Date.now(),
  })
}

function quickSend(text: string) {
  inputText.value = text
  sendMessage()
}

/**
 * 运行中插话：只把补充要求送进当前 run 的邮箱（下一推理边界生效），
 * 不新起一轮、不落会话历史；刷新后这条本地消息会消失。
 */
async function steerCurrent() {
  const text = inputText.value.trim()
  if (!thinking.value || !text) return
  if (pendingFiles.value.length) {
    messageApi.warning('插话暂不支持附件，请先移除附件')
    return
  }
  try {
    const res = await fetch('/api/chat/steer', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        sessionId: activeSessionId.value || undefined,
        message: text,
        userId: sessionId.value,
        accountId: accountStore.activeId,
      }),
    })
    const data = await res.json().catch(() => ({}))
    if (!res.ok || !data.steered) {
      const reason = data.reason === 'steer_queue_full' ? '插话队列已满（最多 5 条）'
        : data.reason === 'no_active_run' ? '当前没有运行中的回答'
        : data.reason === 'not_steerable' ? '当前回答不支持插话（诊断/批量任务）'
        : data.reason === 'message_too_long' ? '插话不能超过 2000 字符'
        : '插话失败'
      messageApi.warning(reason)
      return
    }
    inputText.value = ''
    // 插在正在生成的 assistant 气泡之前：它是本轮用户补充，不是回答之后的新问题；
    // 仅本地展示（服务端零持久化，刷新后消失）。
    const last = messages.value.length - 1
    const at = last >= 0 && messages.value[last].role === 'assistant' ? last : messages.value.length
    messages.value.splice(at, 0, { role: 'user', content: `[插话] ${text}`, timestamp: Date.now() })
    scrollDown()
    messageApi.success('已插话，将在下一轮生效')
  } catch {
    messageApi.warning('插话失败（网络）')
  }
}

/** 运行中排队：当前回答结束后由服务端自动执行；结果无流式，轮询完成后刷新历史。 */
async function queueCurrent() {
  const text = inputText.value.trim()
  if (!thinking.value || !text || queuedChat.value) return
  if (pendingFiles.value.length) {
    messageApi.warning('排队暂不支持附件，请先发送或移除附件')
    return
  }
  try {
    const res = await fetch('/api/chat/queue', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        sessionId: activeSessionId.value || undefined,
        message: text,
        userId: sessionId.value,
        accountId: accountStore.activeId,
      }),
    })
    const data = await res.json().catch(() => ({}))
    if (!res.ok || !data.queued) {
      const reason = data.reason === 'queue_full' ? '已有一条排队消息'
        : data.reason === 'no_active_run' ? '当前没有运行中的回答'
        : data.reason === 'message_too_long' ? '排队消息不能超过 2000 字符'
        : '排队失败'
      messageApi.warning(reason)
      return
    }
    inputText.value = ''
    messages.value.push({ role: 'user', content: `[排队] ${text}`, timestamp: Date.now() })
    const placeholder = reactive({
      role: 'assistant' as const,
      content: '⏳ 已排队，当前回答结束后自动执行…',
      timestamp: Date.now(),
    })
    messages.value.push(placeholder)
    scrollDown()
    const sid = String(data.sessionId || activeSessionId.value || '')
    queuedChat.value = { queueId: String(data.queueId || ''), sid, text, placeholder }
    startQueuePoll(sid)
    messageApi.success('已排队，当前回答结束后自动执行')
  } catch {
    messageApi.warning('排队失败（网络）')
  }
}

function startQueuePoll(sid: string) {
  stopQueuePoll()
  queuePollTimer = setInterval(() => { void pollQueue(sid) }, 2000)
  void pollQueue(sid)
}

function stopQueuePoll() {
  if (queuePollTimer) { clearInterval(queuePollTimer); queuePollTimer = null }
}

/** 切会话/切账号/清空时只清本地排队视图；服务端队列仍按原会话执行。 */
function resetQueueLocal() {
  stopQueuePoll()
  queuedChat.value = null
}

/** 轮询服务端队列；完成/失败后刷新历史（等主回答的 SSE 收尾再刷新）。 */
async function pollQueue(sid: string) {
  const current = queuedChat.value
  if (!current || current.sid !== sid) { stopQueuePoll(); return }
  try {
    const res = await fetch(`/api/chat/queue?sessionId=${encodeURIComponent(sid)}`
      + `&userId=${encodeURIComponent(sessionId.value)}&accountId=${encodeURIComponent(accountStore.activeId)}`)
    if (!res.ok) return
    const data = await res.json().catch(() => ({}))
    const state = String(data.state || '')
    if (!state) {
      // 服务重启/队列被清：没有可等待的状态，别让轮询永久挂着
      if (thinking.value) return
      stopQueuePoll()
      queuedChat.value = null
      messageApi.warning('排队状态已丢失，请重新发送')
      return
    }
    if (state === 'queued') {
      current.placeholder.content = '⏳ 已排队，当前回答结束后自动执行…'
      return
    }
    if (state === 'running') {
      current.placeholder.content = '⏳ 排队消息执行中…（后台执行，完成后自动刷新）'
      return
    }
    if (state === 'done' || state === 'failed' || state === 'cancelled') {
      // 主回答的 result 事件可能还没到——等 thinking 落下来再刷新，避免清掉流式气泡
      if (thinking.value) return
      stopQueuePoll()
      const failed = state !== 'done'
      const failedText = failed ? current.text : ''
      queuedChat.value = null
      if (sid === activeSessionId.value) {
        await restoreHistory()
        void loadGoal()
      }
      if (failed) {
        if (failedText && !inputText.value.trim()) inputText.value = failedText
        messageApi.warning('排队消息未执行：' + (data.error || state)
          + (failedText ? '（已放回输入框）' : ''))
      } else messageApi.success('排队消息已完成')
      fetch(`/api/chat/queue?sessionId=${encodeURIComponent(sid)}`
        + `&userId=${encodeURIComponent(sessionId.value)}&accountId=${encodeURIComponent(accountStore.activeId)}`,
        { method: 'DELETE' }).catch(() => {})
    }
  } catch { /* 网络抖动：下个 tick 再试 */ }
}

async function sendMessage() {
  const text = inputText.value.trim()
  if ((!text && !pendingFiles.value.length) || thinking.value || diagProgress.active) return
  if (text.length > 500) { messageApi.warning('消息长度不能超过500字符'); return }

  // 附件先上传（失败不丢草稿）
  let atts: { id: string; name: string }[] = []
  if (pendingFiles.value.length) {
    try { atts = await uploadPending() }
    catch (e: any) { messageApi.warning(e.message || '附件上传失败'); return }
    clearPending()
  }

  const msgText = text || (atts.length ? '请阅读附件内容并给出要点总结' : '')
  inputText.value = ''
  showExamples.value = false

  // 可见消息带 📎 名称行（附件内容不落历史，仅随本轮 LLM 调用注入）
  const display = msgText + (atts.length ? '\n\n📎 ' + atts.map(a => a.name).join(', ') : '')
  const userMsg: ChatMsg = { role: 'user', content: display, timestamp: Date.now() }
  messages.value.push(userMsg)
  scrollDown()

  thinking.value = true
  // reactive：SSE 回调在 push 之后还会持续改这个对象——必须走响应式代理，
  // 否则流式增量/工具轨迹不会实时渲染（组件测试抓到的真实 bug）
  const assistantMsg: ChatMsg = reactive({ role: 'assistant', content: '', timestamp: Date.now() })
  messages.value.push(assistantMsg)
  scrollDown()
  chatViaStream(msgText, assistantMsg, atts.map(a => a.id))
}

let lastStreamScroll = 0
function scrollStreamThrottled() {
  if (Date.now() - lastStreamScroll > 300) {
    lastStreamScroll = Date.now()
    scrollDown()
  }
}

/** 把一条 chat SSE 事件应用到消息对象；普通对话与 HITL 恢复共用。 */
function applyChatStreamEvent(assistantMsg: ChatMsg, ev: ChatStreamEvent): 'result' | 'error' | null {
  if (ev.status === 'block_start') {
    if (!assistantMsg.blocks) assistantMsg.blocks = []
    assistantMsg.blocks.push({
      index: ev.index ?? 0,
      blockType: (ev.blockType ?? 'text') as 'text' | 'thinking' | 'tool_use' | 'tool_result',
      tool: ev.tool || '', argsSummary: ev.argsSummary || '', summary: ev.summary || '',
      elapsedMs: ev.elapsedMs || 0, text: ev.blockType === 'text' ? '' : undefined,
    })
    if (ev.blockType !== 'text' && assistantMsg.type !== 'tool_trace') {
      assistantMsg.type = 'tool_trace'
      assistantMsg.tools = []
    }
    if (ev.blockType === 'tool_result') {
      assistantMsg.tools?.push({
        tool: ev.tool || '', argsSummary: '', resultSummary: ev.summary || '',
        elapsedMs: ev.elapsedMs || 0, isError: ev.isError === true,
      })
    }
  } else if (ev.status === 'block_delta') {
    const blk = assistantMsg.blocks?.find(b => b.index === ev.index)
    if (blk) blk.text = (blk.text || '') + (ev.text || '')
    assistantMsg.type = undefined
    assistantMsg.content = (assistantMsg.content || '') + (ev.text || '')
    scrollStreamThrottled()
  } else if (ev.status === 'delta') {
    assistantMsg.type = undefined
    assistantMsg.content = (assistantMsg.content || '') + (ev.text || '')
    scrollStreamThrottled()
  } else if (ev.status === 'usage') {
    assistantMsg.usage = {
      prompt: ev.prompt ?? 0, cacheHit: ev.cacheHit ?? 0, completion: ev.completion ?? 0,
    }
  } else if (ev.status === 'tool') {
    if (assistantMsg.type !== 'tool_trace') {
      assistantMsg.type = 'tool_trace'
      assistantMsg.tools = []
    }
    assistantMsg.tools!.push({
      tool: ev.tool || '', argsSummary: ev.argsSummary || '',
      resultSummary: '', elapsedMs: ev.elapsedMs || 0,
    })
    scrollDown()
  } else if (ev.status === 'result') {
    applyChatResponse(ev.data, assistantMsg)
    return 'result'
  } else if (ev.status === 'error') {
    const hint = (ev.condition && ERROR_CONDITION_TEXT[ev.condition]) || ERROR_CONDITION_TEXT.other
    assistantMsg.content = '❌ ' + hint + (ev.message ? '\n\n' + ev.message : '')
    return 'error'
  }
  return null
}

/**
 * 对话 SSE 流式通道 — POST body 传消息，避免长文本/附件列表撞 URL 长度上限。
 * 工具调用事件渐进填进轨迹卡，result 事件形状与 POST /api/chat 一致——
 * applyChatResponse 一套逻辑通吃，HITL 审批卡 / 诊断升级流不受影响。
 */
async function chatViaStream(text: string, assistantMsg: ChatMsg, attachmentIds?: string[]): Promise<boolean> {
  lastStreamScroll = 0
  const abort = new AbortController()
  chatAbortController.value = abort
  let sawResult = false
  try {
    const res = await fetch('/api/chat/stream', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
      body: JSON.stringify({
        userId: sessionId.value || 'default',
        message: text,
        accountId: accountStore.activeId,
        sessionId: activeSessionId.value || undefined,
        attachmentIds: attachmentIds?.length ? attachmentIds : undefined,
      }),
      signal: abort.signal,
    })
    if (!res.ok) {
      const detail = await res.json().catch(() => ({}))
      assistantMsg.content = '❌ ' + (res.status === 403
        ? '对话需要本机访问或 admin token；请使用本机或带鉴权的反向代理'
        : (detail.error || `HTTP ${res.status}`))
      thinking.value = false
      scrollDown()
      return false
    }
    if (!res.headers.get('content-type')?.toLowerCase().includes('text/event-stream')) {
      throw new Error('服务端没有返回 SSE 流')
    }
    if (!res.body) throw new Error('响应没有可读流')

    const reader = res.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    const handleEvent = (ev: ReturnType<typeof parseChatEvent>): boolean => {
      if (!ev) return false
      const outcome = applyChatStreamEvent(assistantMsg, ev)
      if (!outcome) return false
      thinking.value = false
      scrollDown()
      if (outcome === 'result') {
        sawResult = true
        refreshSessions()   // 首条消息后服务端才建会话——同步会话列表与当前 id
        void loadGoal()
      }
      return true
    }

    try {
      while (!sawResult) {
        const { done, value } = await reader.read()
        if (done) break
        buffer += decoder.decode(value, { stream: true })
        let nl: number
        while ((nl = buffer.indexOf('\n')) >= 0 && !sawResult) {
          const line = buffer.slice(0, nl).replace(/\r$/, '')
          buffer = buffer.slice(nl + 1)
          if (!line.startsWith('data:')) continue
          const raw = line.slice(5).trim()
          if (!raw) continue
          try {
            const ev = parseChatEvent(JSON.parse(raw))
            if (handleEvent(ev)) break
          } catch { /* skip parse errors */ }
        }
      }
    } finally {
      try { await reader.cancel() } catch { /* already closed */ }
    }
    if (!sawResult && thinking.value) {
      assistantMsg.content = '⚠️ 连接中断——回复可能已在后台完成，刷新会话可见'
      thinking.value = false
      scrollDown()
    }
    return sawResult
  } catch (e) {
    if (abort.signal.aborted) return false
    if (!thinking.value) return false
    assistantMsg.content = '⚠️ 连接中断——回复可能已在后台完成，刷新会话可见'
    thinking.value = false
    scrollDown()
    return false
  } finally {
    if (chatAbortController.value === abort) chatAbortController.value = null
  }
}

/** 停止当前回复：先请求服务端停止运行，再关闭 SSE。 */
async function stopWaiting() {
  try {
    await fetch('/api/chat/stop', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        sessionId: activeSessionId.value || undefined,
        userId: sessionId.value,
        accountId: accountStore.activeId,
      }),
    })
  } catch { /* 停止失败也关闭本地流，服务端结果仍会落历史 */ }
  chatAbortController.value?.abort()
  chatAbortController.value = null
  if (thinking.value) {
    const lastMsg = messages.value[messages.value.length - 1]
    if (lastMsg?.role === 'assistant' && !lastMsg.content) {
      lastMsg.content = '⏹ 已停止当前回答'
    }
    thinking.value = false
  }
}

/** 最后一条 assistant 回复可重新生成：存在前置 user 消息且不在请求中。 */
const canRegenerate = computed(() => {
  if (thinking.value || diagProgress.active) return false
  const n = messages.value.length
  return n >= 2 && messages.value[n - 1].role === 'assistant'
    && messages.value[n - 2].role === 'user'
})

/** 重新生成：先让服务端截掉最后 user/assistant，再按原问题重发。 */
async function regenerate() {
  if (!canRegenerate.value) return
  const lastUser = messages.value[messages.value.length - 2]
  const text = lastUser.content
  let serverText = text
  let attachmentIds: string[] = []
  try {
    const res = await fetch(`/api/chat/session/regenerate?sessionId=${encodeURIComponent(activeSessionId.value)}`
      + `&userId=${encodeURIComponent(sessionId.value)}&${accountQuery()}`, { method: 'POST' })
    if (!res.ok) {
      const detail = await res.json().catch(() => ({}))
      messageApi.warning('重新生成失败：' + (detail.error || `HTTP ${res.status}`))
      return
    }
    const data = await res.json()
    serverText = data.message || text
    attachmentIds = Array.isArray(data.attachmentIds) ? data.attachmentIds : []
    if (data.persisted === false) {
      // 服务端回滚内存，保留原消息；不得继续丢弃本地回复或发起生成。
      messageApi.warning('重新生成前的截断未落盘：已保留原消息，请重试')
      return
    }
  } catch { messageApi.warning('重新生成失败（网络）'); return }
  messages.value.splice(messages.value.length - 1, 1)   // 丢弃旧回复
  thinking.value = true
  // reactive：SSE 回调在 push 之后还会持续改这个对象——必须走响应式代理，
  // 否则流式增量/工具轨迹不会实时渲染（组件测试抓到的真实 bug）
  const assistantMsg: ChatMsg = reactive({ role: 'assistant', content: '', timestamp: Date.now() })
  messages.value.push(assistantMsg)
  scrollDown()
  const ok = await chatViaStream(serverText, assistantMsg, attachmentIds)
  if (!ok) {
    // 服务端已截断旧轮；至少把问题放回输入框，用户可重新发送。
    inputText.value = serverText
    messageApi.warning('重新生成未完成，问题已放回输入框')
  }
}

/** 消息的思考块文本（无则空串 —— 空则不渲染折叠区）。 */
function thinkingText(m: ChatMsg): string {
  if (!m.blocks?.length) return ''
  return m.blocks.filter(b => b.blockType === 'thinking')
    .map(b => b.text || '').join('\n').trim()
}

/** token 用量徽标：缓存命中率 + 总量（无缓存数据只出总量）。 */
function cachePct(u: LlmUsageInfo): string {
  return u.cacheHit >= 0 && u.prompt > 0 ? `cache ${Math.round((u.cacheHit / u.prompt) * 100)}%` : 'cache —'
}

function fmtTokens(n: number): string {
  return n >= 1000 ? (n / 1000).toFixed(1) + 'k' : String(n)
}

/** 复制消息原文（纯文本，不带渲染样式）。 */
async function copyMessage(m: ChatMsg) {
  try {
    await navigator.clipboard.writeText(m.content)
    messageApi.success('已复制')
  } catch {
    messageApi.warning('复制失败（浏览器剪贴板权限）')
  }
}

/** 响应类型 → 消息渲染（sendMessage 与 HITL 恢复共用，前端 agent 化 F1）。 */
function applyChatResponse(data: any, assistantMsg: ChatMsg) {
  switch (data.type) {
    case 'TEXT':
      assistantMsg.content = data.text
      break
    case 'TOOL_TRACE':
      assistantMsg.type = 'tool_trace'
      assistantMsg.tools = data.tools
      assistantMsg.content = data.text
      break
    case 'APPROVAL_REQUEST':
      assistantMsg.type = 'approval'
      assistantMsg.content = data.text
      assistantMsg.approval = {
        sessionId: data.sessionId,
        userId: sessionId.value,
        accountId: accountStore.activeId,
        batchId: data.batchId,
        cards: data.cards,
        toolCallId: data.toolCallId,
        toolName: data.toolName,
        toolArgsJson: data.toolArgsJson,
      }
      break
    case 'DIAGNOSIS_STREAMING':
      assistantMsg.content = '正在诊断 ' + data.code + '，请稍候...'
      if (data.sessionId) {
        activeSessionId.value = data.sessionId
        localStorage.setItem('chat_session_id', data.sessionId)
      }
      startDiagnosisProgress(data.code, marketStreamUrl(data.market, data.streamUrl),
        data.sessionId || activeSessionId.value)
      break
    case 'DIAGNOSIS':
      assistantMsg.content = formatDiagText(normalizeDiagView(data.result, 'live'))
      break
    case 'RECOMMENDATIONS':
      assistantMsg.type = 'recommendations'
      assistantMsg.recommendations = data.recommendations
      assistantMsg.content = data.text
      break
    case 'PROFILE_GUIDANCE':
      assistantMsg.content = data.text
      break
    case 'BUSY':
      assistantMsg.content = data.text || '上一条消息还在处理中，请稍候或先停止。'
      break
    case 'ERROR': {
      const hint = ERROR_CONDITION_TEXT[data.condition] || ERROR_CONDITION_TEXT.other
      assistantMsg.content = '❌ ' + hint + (data.text ? '\n\n' + data.text : '')
      break
    }
    default:
      assistantMsg.content = data.text || '收到响应（类型: ' + data.type + '）'
  }
}

/** 审批流的渲染目标：一张审批卡对应一条 assistant 消息。 */
const approvalStreamTargets = new WeakMap<ChatMsg, ChatMsg>()

function ensureApprovalTarget(owner: ChatMsg): ChatMsg {
  let target = approvalStreamTargets.get(owner)
  if (!target) {
    target = reactive({ role: 'assistant', content: '', timestamp: Date.now() }) as ChatMsg
    messages.value.push(target)
    approvalStreamTargets.set(owner, target)
  }
  return target
}

/** 审批决定最终触发续跑：先建消息壳，后续 delta/tool 都写进这一条。 */
function onApprovalStreamStart(owner: ChatMsg) {
  ensureApprovalTarget(owner)
  thinking.value = true
  scrollDown()
}

function onApprovalStreamEvent(owner: ChatMsg, ev: Record<string, any>) {
  const target = ensureApprovalTarget(owner)
  applyChatStreamEvent(target, ev as ChatStreamEvent)
}

/** HITL 审批最终响应 → 写回审批对应的同一条 assistant 消息。 */
function onApprovalResponded(owner: ChatMsg, payload: Record<string, any>) {
  const target = ensureApprovalTarget(owner)
  owner.resolved = true
  applyChatResponse(payload, target)
  approvalStreamTargets.delete(owner)
  thinking.value = false
  scrollDown()
  refreshSessions()
  void loadGoal()
}

/** 只有 A 股一条诊断管线，url 原样返回（港股/美股端点已移除）。 */
function marketStreamUrl(_market: string | undefined, url: string): string {
  return url
}

/** 深度诊断 SSE 已出最终结果 → 让服务端补写到发起会话历史（刷新后仍可见）。 */
async function persistDiagnosisResult(code: string, ownerSessionId?: string) {
  const sid = ownerSessionId || activeSessionId.value
  if (!sid) return
  try {
    await fetch('/api/chat/diagnosis', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        sessionId: sid,
        userId: sessionId.value,
        accountId: accountStore.activeId,
        code,
      }),
    })
    refreshSessions()
  } catch { /* 结果已在诊断账本；补写失败不阻断页面展示 */ }
}

/** 启动诊断进度条（独立于对话消息） */
function startDiagnosisProgress(code: string, streamUrl: string, ownerSessionId?: string) {
  // 关闭旧连接
  if (diagEventSource) { diagEventSource.close(); diagEventSource = null }

  diagProgress.active = true
  diagProgress.code = code
  diagProgress.percent = 0
  diagProgress.status = '准备诊断...'
  diagProgress.analysts = []

  const es = new EventSource(streamUrl)
  diagEventSource = es

  es.onmessage = (e) => {
    try {
      if (e.data.startsWith(':')) return // heartbeat
      const event = parseDiagEvent(JSON.parse(e.data))
      if (!event) return

      if (event.status === 'result') {
        diagProgress.percent = 100
        diagProgress.status = '✅ 诊断完成'
        es.close()
        diagEventSource = null
        // 结果追加为当前聊天；切走过会话时只补写发起会话，不污染当前会话。
        const result = event.extra || event
        const owner = ownerSessionId || activeSessionId.value
        if (!owner || owner === activeSessionId.value) {
          messages.value.push({
            role: 'assistant',
            content: formatDiagText(normalizeDiagView(result, 'live')),
            timestamp: Date.now(),
          })
          scrollDown()
        }
        void persistDiagnosisResult(code, owner)
        return
      }

      if (event.status === 'error') {
        diagProgress.status = '❌ ' + (event.message || '诊断失败')
        es.close()
        diagEventSource = null
        return
      }

      // 更新进度
      if (event.progress !== undefined) {
        diagProgress.percent = event.progress
        diagProgress.status = event.label || event.message || '诊断中...'
      }

      // 更新分析师列表
      if (event.node && event.status) {
        const label = event.label || event.node
        const idx = diagProgress.analysts.findIndex(a => a.name === event.node)
        if (idx >= 0) {
          diagProgress.analysts[idx].status =
            event.status === 'done' ? 'done' : event.status === 'start' ? 'running' : 'pending'
        } else if (event.status === 'start' || event.status === 'done') {
          diagProgress.analysts.push({ name: event.node, label, status: event.status === 'done' ? 'done' : 'running' })
        }
      }
    } catch (_) { /* skip parse errors */ }
  }

  es.onerror = () => {
    if (!diagProgress.active) return
    diagProgress.status = '⚠️ 连接中断，请重试'
    es.close()
    diagEventSource = null
  }
}
/** 会话改名（空 = 清除自定义标题）。 */
async function renameSession(sid?: string) {
  const target = sid || activeSessionId.value
  if (!target || thinking.value) return
  const current = sessions.value.find(s => s.sessionId === target)
  const name = prompt('会话名称（留空恢复默认预览）', current?.title || current?.preview || '')
  if (name === null) return
  try {
    const res = await fetch(`/api/chat/session/rename?userId=${encodeURIComponent(sessionId.value)}`
      + `&${accountQuery()}&sessionId=${encodeURIComponent(target)}&title=${encodeURIComponent(name)}`, { method: 'POST' })
    if (!res.ok) { messageApi.warning('改名失败：' + (await res.text())); return }
    await refreshSessions()
    messageApi.success('已改名')
  } catch { messageApi.warning('改名失败（网络）') }
}

/** 删除指定会话（归属校验在服务端；删当前会回落新会话）。 */
async function deleteSession(sid: string) {
  if (!sid || thinking.value) return
  const current = sessions.value.find(s => s.sessionId === sid)
  const label = current?.title || current?.preview || sid.substring(0, 13)
  if (!confirm(`删除会话「${label}」？消息记录将从服务端删除。`)) return
  try {
    const res = await fetch(`/api/chat/session?sessionId=${encodeURIComponent(sid)}`
      + `&userId=${encodeURIComponent(sessionId.value)}&${accountQuery()}`, { method: 'DELETE' })
    if (!res.ok) { messageApi.warning('删除失败：' + (await res.text())); return }
    const wasCurrent = sid === activeSessionId.value
    await refreshSessions()
    if (wasCurrent) {
      resetQueueLocal()
      activeSessionId.value = ''
      localStorage.removeItem('chat_session_id')
      messages.value = []
      pushGreeting()
    }
    messageApi.success('会话已删除')
  } catch { messageApi.warning('删除失败（网络）') }
}

/** 开新会话：后端 createSession（旧会话保留，可从下拉切回）。 */
async function newSession() {
  if (thinking.value) return
  try {
    const res = await fetch(`/api/chat/session/new?userId=${encodeURIComponent(sessionId.value)}&${accountQuery()}`, { method: 'POST' })
    if (!res.ok) { messageApi.warning('新建会话失败'); return }
    const data = await res.json()
    resetQueueLocal()
    activeSessionId.value = data.sessionId
    localStorage.setItem('chat_session_id', data.sessionId)
    messages.value = []
    pushGreeting()
    refreshSessions()
    messageApi.success('已开始新会话')
  } catch { messageApi.warning('新建会话失败（网络）') }
}

async function clearHistory() {
  if (!confirm('确定清空当前会话的对话历史吗？（服务端会话记录一并删除）')) return
  // 清空调当前会话的服务端真源（内存 + 磁盘）；服务端忙/有审批时拒绝，不能只清本地视图
  if (activeSessionId.value) {
    try {
      const res = await fetch(`/api/chat/session?sessionId=${encodeURIComponent(activeSessionId.value)}&userId=${encodeURIComponent(sessionId.value)}&${accountQuery()}`, { method: 'DELETE' })
      if (!res.ok) {
        const detail = await res.json().catch(() => ({}))
        messageApi.warning('清空失败：' + (detail.error || `HTTP ${res.status}`))
        return
      }
    } catch {
      messageApi.warning('清空失败（网络）')
      return
    }
  }
  resetQueueLocal()
  messages.value = []
  activeSessionId.value = ''
  localStorage.removeItem('chat_session_id')
  sessions.value = []
  pushGreeting()
  messageApi.success('对话历史已清空')
}

async function exportChat(format: 'md' | 'json') {
  try {
    const params = new URLSearchParams({
      userId: sessionId.value,
      accountId: accountStore.activeId,
      format,
    })
    if (activeSessionId.value) params.set('sessionId', activeSessionId.value)
    const r = await fetch('/api/export/chat?' + params.toString())
    if (!r.ok) {
      const body = await r.json().catch(() => ({}))
      messageApi.warning('导出失败：' + (body.error || `HTTP ${r.status}`))
      return
    }
    const blob = await r.blob()
    const disp = r.headers.get('content-disposition') || ''
    const name = /filename="?([^";]+)"?/i.exec(disp)?.[1] || `chat-${Date.now()}.${format}`
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url; a.download = name; a.click()
    URL.revokeObjectURL(url)
    messageApi.success('对话已导出：' + name)
  } catch {
    messageApi.warning('导出失败（网络）')
  }
}

function scrollDown() {
  nextTick(() => { msgContainer.value?.scrollTo({ top: msgContainer.value.scrollHeight, behavior: 'smooth' }) })
}

function formatTime(ts: number): string {
  return new Date(ts).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
}

// markdown 渲染（对标 chat-demo）：GFM 表格/列表/代码块 + DOMPurify 消毒——
// LLM 文本（含被注入的新闻原文）不得直接进 innerHTML（审计 A1，消毒不变）
marked.setOptions({ gfm: true, breaks: true })
// 外链一律新开页且不带反向引用
DOMPurify.addHook('afterSanitizeAttributes', (node) => {
  if ((node as HTMLElement).tagName === 'A') {
    node.setAttribute('target', '_blank')
    node.setAttribute('rel', 'noopener noreferrer')
  }
})

function renderMarkdown(text: string): string {
  if (!text) return ''
  const html = marked.parse(text, { async: false }) as string
  return DOMPurify.sanitize(html)
}
</script>

<style scoped>
.chat-container {
  display: flex; flex-direction: column;
  height: calc(100% - 32px); min-height: 0;
  max-width: 1160px; margin: 16px auto;
  background: var(--surface); border: 1px solid var(--border);
  border-radius: 16px; overflow: hidden; box-shadow: var(--shadow);
}
.chat-header {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  padding: 12px 18px; border-bottom: 1px solid var(--border); background: var(--surface-2);
}
.header-left { display: flex; align-items: center; gap: 10px; min-width: 0; }
.chat-title { font-weight: 600; font-size: 14px; color: var(--text); }
.session-id { font-size: 11px; color: var(--text-3); font-family: ui-monospace, SFMono-Regular, monospace; }
.session-select { width: 190px; }
.header-right { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; justify-content: flex-end; }
.chat-messages {
  flex: 1; overflow-y: auto; padding: 22px 24px;
  display: flex; flex-direction: column; gap: 18px; scroll-behavior: smooth;
  background: radial-gradient(1200px 400px at 50% -10%, var(--accent-soft), transparent 60%);
}
.chat-messages--intro { justify-content: center; }
.chat-messages--intro .chat-msg.assistant,
.chat-messages--intro .chat-msg.user { align-self: center; max-width: min(640px, 88%); }
.intro-actions { display: flex; gap: 8px; justify-content: center; flex-wrap: wrap; }
.chat-msg { display: flex; gap: 10px; max-width: 88%; animation: slideIn .22s ease-out; }
@keyframes slideIn { from { opacity: 0; transform: translateY(6px); } to { opacity: 1; transform: translateY(0); } }
.chat-msg.user { align-self: flex-end; flex-direction: row-reverse; }
.chat-msg.assistant { align-self: flex-start; }
.chat-avatar {
  width: 28px; height: 28px; border-radius: 9px; background: var(--surface-3);
  border: 1px solid var(--border); display: flex; align-items: center; justify-content: center;
  font-size: 14px; flex-shrink: 0; margin-top: 2px;
}
.chat-bubble {
  padding: 12px 15px; border-radius: 14px; font-size: 13px; line-height: 1.72;
  max-width: 100%; overflow-wrap: break-word;
}
.chat-msg.user .chat-bubble { background: var(--accent); color: #fff; border-bottom-right-radius: 5px; }
.chat-msg--hit .chat-bubble { outline: 2px solid var(--accent); outline-offset: 2px; }
.search-row { display: flex; gap: 8px; }
.search-hint { color: var(--text-3); font-size: 11px; margin: 8px 0; }
.search-error { color: var(--danger); font-size: 12px; }
.search-empty { color: var(--text-3); font-size: 12px; text-align: center; padding: 16px; }
.search-results { display: flex; flex-direction: column; gap: 6px; max-height: 420px; overflow: auto; }
.search-hit { text-align: left; border: 1px solid var(--border); background: var(--surface-2); border-radius: 8px; padding: 8px 10px; cursor: pointer; }
.search-hit:hover { border-color: var(--accent); }
.search-hit-head { display: flex; gap: 8px; align-items: baseline; font-size: 11px; }
.search-role { color: var(--accent); font-weight: 600; }
.search-title { color: var(--text-2); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.search-time { color: var(--text-3); margin-left: auto; font-family: ui-monospace, monospace; }
.search-snippet { color: var(--text); font-size: 12px; margin-top: 4px; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.chat-msg.assistant .chat-bubble { background: var(--surface-2); color: var(--text); border: 1px solid var(--border); border-bottom-left-radius: 5px; }
.chat-timestamp { font-size: 10px; color: var(--text-3); margin-bottom: 4px; }
.msg-actions { display: flex; gap: 4px; margin-top: 6px; opacity: 0; transition: opacity .15s; }
.chat-msg:hover .msg-actions { opacity: 1; }
.usage-info { font-size: 10px; color: var(--success); align-self: center; white-space: nowrap; font-variant-numeric: tabular-nums; }
.block-thinking { margin: 6px 0; font-size: 12px; color: var(--text-3); }
.block-thinking summary { cursor: pointer; color: var(--text-3); user-select: none; }
.thinking-body {
  margin-top: 6px; padding: 8px 10px; background: var(--surface-3);
  border-left: 2px solid var(--border-strong); border-radius: 6px;
  white-space: pre-wrap; max-height: 200px; overflow-y: auto; color: var(--text-2);
}
.edit-box { margin-top: 6px; display: flex; flex-direction: column; gap: 6px; }
.edit-actions { display: flex; gap: 6px; justify-content: flex-end; }

/* markdown 渲染样式（诊断报告含表格/列表/代码块） */
.chat-content :deep(table) { border-collapse: collapse; margin: 8px 0; font-size: 12px; width: 100%; }
.chat-content :deep(th), .chat-content :deep(td) { border: 1px solid var(--border); padding: 6px 10px; text-align: left; }
.chat-content :deep(th) { background: var(--surface-3); color: var(--text-2); font-weight: 600; }
.chat-content :deep(pre) { background: var(--bg); border: 1px solid var(--border); border-radius: 8px; padding: 10px 12px; overflow-x: auto; margin: 8px 0; }
.chat-content :deep(code) { background: var(--surface-3); color: var(--text); padding: 1px 5px; border-radius: 4px; font-size: 12px; }
.chat-content :deep(pre code) { padding: 0; background: none; }
.chat-content :deep(ul), .chat-content :deep(ol) { margin: 6px 0; padding-left: 22px; }
.chat-content :deep(h1), .chat-content :deep(h2), .chat-content :deep(h3) { margin: 12px 0 6px; color: var(--text); }
.chat-content :deep(blockquote) { border-left: 3px solid var(--border-strong); margin: 8px 0; padding: 2px 12px; color: var(--text-2); background: var(--surface-3); border-radius: 0 6px 6px 0; }
.chat-content :deep(a) { color: var(--accent); }
.chat-bubble.thinking { padding: 14px 18px; display: flex; align-items: center; gap: 8px; }
.thinking-text { font-size: 12px; color: var(--text-3); }
.dot { animation: blink 1.4s infinite; margin: 0 2px; color: var(--text-3); font-size: 16px; }
.dot:nth-child(2) { animation-delay: .2s; }
.dot:nth-child(3) { animation-delay: .4s; }
@keyframes blink { 0%, 60%, 100% { opacity: .2; } 30% { opacity: 1; } }

/* 诊断进度条（独立于对话消息） */
.diag-progress-bar { padding: 10px 20px; background: var(--surface-2); border-top: 1px solid var(--border); }
.progress-header { display: flex; align-items: center; gap: 8px; margin-bottom: 7px; font-size: 12px; }
.progress-icon { font-size: 14px; }
.progress-status { flex: 1; color: var(--text-2); }
.progress-percent { color: var(--accent); font-weight: 600; font-variant-numeric: tabular-nums; }
.progress-track { height: 4px; background: var(--surface-3); border-radius: 999px; overflow: hidden; }
.progress-fill { height: 100%; background: var(--accent); border-radius: inherit; transition: width .3s ease; }
.progress-analysts { margin-top: 8px; display: flex; flex-wrap: wrap; gap: 4px; }
.pa-item { display: flex; align-items: center; gap: 4px; padding: 3px 8px; background: var(--surface-3); border-radius: 6px; font-size: 11px; color: var(--text-3); }
.pa-item.done { color: var(--success); }
.pa-item.running { color: var(--accent); animation: pulse 1.5s ease-in-out infinite; }
@keyframes pulse { 0%, 100% { opacity: 1; } 50% { opacity: .55; } }

/* 推荐卡片 */
.rec-cards { display: flex; flex-direction: column; gap: 8px; margin: 8px 0; }
.rec-card { background: var(--surface-3); border-radius: 10px; padding: 11px 12px; cursor: pointer; transition: .16s ease; border: 1px solid var(--border); }
.rec-card:hover { border-color: var(--border-strong); background: var(--surface-2); }
.rec-header { display: flex; align-items: center; gap: 8px; margin-bottom: 5px; }
.rec-code { font-weight: 600; color: var(--accent); font-family: ui-monospace, monospace; }
.rec-name { flex: 1; color: var(--text); }
.rec-score { color: var(--warning); font-weight: 600; font-size: 12px; }
.rec-reason { font-size: 12px; color: var(--text-3); margin-bottom: 8px; }

.chat-empty { flex: 1; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 10px; color: var(--text-3); }
.empty-icon { font-size: 34px; opacity: .45; }
.empty-title { font-size: 16px; font-weight: 600; color: var(--text-2); }
.empty-desc { font-size: 12px; }
.quick-actions { display: flex; gap: 8px; margin-top: 14px; flex-wrap: wrap; justify-content: center; }
.chat-input-area { padding: 12px 18px 14px; border-top: 1px solid var(--border); background: var(--surface-2); }
.input-toolbar { display: flex; align-items: center; justify-content: space-between; margin-bottom: 8px; }
.char-count { font-size: 10px; color: var(--text-3); font-variant-numeric: tabular-nums; }
.char-count.warn { color: var(--warning); }
.att-chips { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; }
.att-btn { font-size: 15px; }
.att-thumb { width: 28px; height: 28px; object-fit: cover; border-radius: 4px;
  vertical-align: middle; margin-right: 4px; }
.input-row { display: flex; gap: 8px; align-items: flex-end; }
.input-row :deep(.n-input) { flex: 1; }
.input-row :deep(.n-input__textarea-el) { line-height: 1.6; }
.send-btn { height: 34px; min-width: 68px; }
.steer-btn { height: 34px; }
.queue-btn { height: 34px; }
.goal-bar { padding: 6px 12px; border-top: 1px solid rgba(128,128,128,.18); background: rgba(128,128,128,.04); }
.goal-main { display: flex; align-items: center; gap: 8px; }
.goal-icon { flex: none; }
.goal-text { flex: 1; min-width: 0; }
.goal-objective { font-size: 12px; font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.goal-sub { font-size: 11px; opacity: .72; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
@media (max-width: 600px) {
  .goal-main { flex-wrap: wrap; }
  .goal-text { flex-basis: calc(100% - 28px); }
}
.example-prompts { margin-top: 8px; display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.example-label { font-size: 11px; color: var(--text-3); }

@media (max-width: 900px) {
  .chat-container { height: calc(100% - 16px); margin: 8px; border-radius: 12px; }
  .chat-header { padding: 10px 12px; }
  .header-right :deep(.n-button) { font-size: 11px; }
  .chat-messages { padding: 14px 12px; }
  .chat-msg { max-width: 94%; }
  .chat-input-area { padding: 10px 12px 12px; }
}
</style>
