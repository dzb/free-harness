<script setup lang="ts">
/**
 * HITL 审批卡（前端 agent 化 F1）——agent 请批工具调用时的交互卡片。
 *
 * <p>2026-12 审批 v2：一批多张卡时逐张展示；每张决定后若本批仍有未决卡，
 * 服务端返回 APPROVAL_REQUEST（剩余卡），组件原地切到下一张，全部决策齐备
 * 才把最终续跑响应 emit 给父组件。
 */
import { computed, ref } from 'vue'
import { NButton, NInput, NSpace, NTag, useMessage } from 'naive-ui'
import { parseChatEvent } from '../../utils/diagnosisFormat'

export interface ApprovalCard {
  callId?: string
  toolCallId?: string
  toolName: string
  title?: string
  summary?: string
  argsJson?: string
  toolArgsJson?: string
  reason?: string
  alwaysAsk?: boolean
}

const props = defineProps<{
  sessionId: string
  /** 可选：服务端审批/模式端点的归属校验；旧调用方缺省时服务端按 local/default 处理。 */
  userId?: string
  accountId?: string
  batchId?: string
  cards?: ApprovalCard[]
  /** 兼容 v1 单卡协议 */
  toolCallId?: string
  toolName?: string
  toolArgsJson?: string
}>()

const emit = defineEmits<{
  (e: 'responded', payload: Record<string, any>): void
  (e: 'stream-start'): void
  (e: 'stream-event', ev: Record<string, any>): void
}>()

const message = useMessage()
const deciding = ref(false)
const decided = ref<'approve' | 'reject' | 'skip' | null>(null)
const localCards = ref<ApprovalCard[]>(normalize(props))
const editing = ref(false)
const editedJson = ref('')
const editError = ref('')
const modifiedArgs = ref<Record<string, any> | null>(null)

function normalize(p: typeof props): ApprovalCard[] {
  if (p.cards && p.cards.length) return p.cards.map((c) => ({ ...c }))
  if (p.toolCallId) {
    return [{
      callId: p.toolCallId,
      toolCallId: p.toolCallId,
      toolName: p.toolName || '',
      title: p.toolName || '',
      summary: p.toolArgsJson || '',
      argsJson: p.toolArgsJson || '',
    }]
  }
  return []
}

const current = computed(() => localCards.value[0])
const total = computed(() => localCards.value.length)
const callId = computed(() => current.value?.callId || current.value?.toolCallId || '')
const args = computed(() => current.value?.argsJson || current.value?.toolArgsJson || '')

/** 尽量美化；坏 JSON 原样给用户（后端会再校验）。 */
function prettyArgs(raw: string): string {
  try {
    return JSON.stringify(JSON.parse(raw || '{}'), null, 2)
  } catch {
    return raw || '{}'
  }
}

function resetEdit() {
  editing.value = false
  editedJson.value = ''
  editError.value = ''
  modifiedArgs.value = null
}

function startEdit() {
  editError.value = ''
  editedJson.value = modifiedArgs.value
    ? JSON.stringify(modifiedArgs.value, null, 2)
    : prettyArgs(args.value)
  editing.value = true
}

function cancelEdit() {
  editing.value = false
  editError.value = ''
}

function saveEdit() {
  try {
    const parsed = JSON.parse(editedJson.value || '{}')
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new Error('参数必须是 JSON 对象，例如 {"code":"600519"}')
    }
    modifiedArgs.value = Object.keys(parsed).length ? parsed as Record<string, any> : null
    editing.value = false
    editError.value = ''
    message.success(modifiedArgs.value ? '参数已修改，批准时生效' : '已恢复为原参数')
  } catch (e) {
    editError.value = e instanceof Error ? e.message : String(e)
  }
}

function resetOriginal() {
  modifiedArgs.value = null
  editedJson.value = prettyArgs(args.value)
  editError.value = ''
  editing.value = false
}

async function respond(decision: 'approve' | 'reject' | 'skip', remember = false) {
  if (deciding.value || !current.value) return
  deciding.value = true
  decided.value = decision
  let streamStarted = false
  const startStream = () => {
    if (!streamStarted) {
      streamStarted = true
      emit('stream-start')
    }
  }
  let reader: ReadableStreamDefaultReader<Uint8Array> | null = null
  const handleJsonResult = (data: Record<string, any>) => {
    if (data?.type === 'APPROVAL_REQUEST') {
      const next = normalize({
        ...props,
        cards: data.cards,
        toolCallId: data.toolCallId,
        toolName: data.toolName,
        toolArgsJson: data.toolArgsJson,
      })
      if (next.length) {
        localCards.value = next
        deciding.value = false
        decided.value = null
        resetEdit()
        message.info(`还剩 ${next.length} 张待批准`)
        return
      }
    }
    message.success(decision === 'approve'
      ? (remember ? '已批准并记住同类操作' : '已批准，agent 继续执行')
      : decision === 'skip' ? '已跳过' : '已拒绝')
    emit('responded', data)
  }
  try {
    const body: Record<string, any> = {
      sessionId: props.sessionId,
      toolCallId: callId.value,
      decision,
    }
    if (props.userId) body.userId = props.userId
    if (props.accountId) body.accountId = props.accountId
    if (remember && decision === 'approve') body.remember = true
    if (decision === 'approve' && modifiedArgs.value
        && Object.keys(modifiedArgs.value).length) {
      body.modifiedArgs = modifiedArgs.value
    }
    const r = await fetch('/api/chat/hitl/respond?stream=1', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
      body: JSON.stringify(body),
    })
    if (!r.ok) {
      const detail = await r.json().catch(() => ({}))
      throw new Error(r.status === 403
        ? '审批需要本机访问或 admin token；请使用本机或带鉴权的反向代理'
        : (detail.error || `HTTP ${r.status}`))
    }
    // 跨版本兼容：旧后端没有 SSE 恢复，仍返回 application/json。
    const contentType = (r.headers.get('content-type') || '').toLowerCase()
    if (!contentType.includes('text/event-stream')) {
      const data = await r.json().catch(() => null)
      if (!data) throw new Error('审批恢复返回无法解析')
      handleJsonResult(data as Record<string, any>)
      return
    }
    if (!r.body) throw new Error('审批恢复没有可读流')

    reader = r.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''
    let finalData: Record<string, any> | null = null
    let errorData: Record<string, any> | null = null
    let partial = false

    const handleLine = (line: string) => {
      if (!line.startsWith('data:')) return
      const raw = line.slice(5).trim()
      if (!raw) return
      let ev: Record<string, any> | null = null
      try { ev = parseChatEvent(JSON.parse(raw)) } catch { return }
      if (!ev) return
      if (ev.status === 'reset' || ev.status === 'start' || ev.status === 'done') return
      if (ev.status === 'result') {
        const data = ev.data as Record<string, any>
        if (data?.type === 'APPROVAL_REQUEST') {
          partial = true
          const next = normalize({
            ...props,
            cards: data.cards,
            toolCallId: data.toolCallId,
            toolName: data.toolName,
            toolArgsJson: data.toolArgsJson,
          })
          if (next.length) {
            localCards.value = next
            deciding.value = false
            decided.value = null
            resetEdit()
            message.info(`还剩 ${next.length} 张待批准`)
          }
          return
        }
        finalData = data || {}
        return
      }
      if (ev.status === 'error') {
        errorData = {
          type: 'ERROR',
          condition: ev.condition || 'other',
          text: ev.message || '审批恢复失败',
        }
        startStream()
        emit('stream-event', ev)
        return
      }
      // block / usage / 旧协议增量：先建父消息，再转发给统一渲染器
      startStream()
      emit('stream-event', ev)
    }

    while (!partial && !finalData && !errorData) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      let nl: number
      while ((nl = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, nl).replace(/\r$/, '')
        buffer = buffer.slice(nl + 1)
        handleLine(line)
        if (partial || finalData || errorData) break
      }
    }
    if (!partial && !finalData && !errorData && buffer) handleLine(buffer.replace(/\r$/, ''))

    if (partial) return
    if (errorData) {
      const err = errorData as unknown as Record<string, any>
      message.error(err.text || '审批恢复失败')
      emit('responded', err)
      return
    }
    if (!finalData) throw new Error('审批恢复流未返回结果')
    handleJsonResult(finalData)
  } catch (e) {
    const text = e instanceof Error ? e.message : String(e)
    message.error(text)
    // 已经开始向父组件推流时，必须给一个终态，否则 ChatPanel 会一直处于 thinking。
    if (streamStarted) {
      emit('responded', { type: 'ERROR', condition: 'other', text })
    }
    deciding.value = false
    decided.value = null
  } finally {
    // 读到 result 后主动取消，避免留下未读完的响应体/连接。
    if (reader) {
      try { await reader.cancel() } catch { /* 已关闭/已取消 */ }
    }
  }
}
</script>

<template>
  <div class="approval-card">
    <div class="approval-head">
      ⏸️ 工具调用待批准
      <NTag v-if="total > 1" size="small" :bordered="false" type="warning">
        第 1 / {{ total }} 张
      </NTag>
    </div>
    <div v-if="current" class="approval-body">
      <div class="title">
        {{ current.title || current.toolName }}
        <span class="tool">{{ current.toolName }}</span>
      </div>
      <div v-if="current.summary" class="line">参数：{{ current.summary }}</div>
      <div v-if="current.reason" class="line reason">原因：{{ current.reason }}</div>
      <div v-if="current.alwaysAsk" class="line danger">⚠ 高风险操作：每次都需要确认</div>
      <details v-if="args && args !== '{}'" class="raw">
        <summary>原始参数</summary>
        <pre>{{ args }}</pre>
      </details>
    </div>
    <div v-if="modifiedArgs && !editing" class="edit-note">
      已修改 {{ Object.keys(modifiedArgs).length }} 个参数，批准时将使用修改值
    </div>
    <div v-if="editing" class="edit-area">
      <NInput
        v-model:value="editedJson"
        type="textarea"
        :autosize="{ minRows: 3, maxRows: 12 }"
        placeholder='例如 {"code":"600519"}'
      />
      <div class="edit-hint">只覆盖给出的键，未给出的键保留原值；置 null 可清空该键。</div>
      <div v-if="editError" class="edit-error">{{ editError }}</div>
      <NSpace :size="8">
        <NButton size="small" type="primary" @click="saveEdit">保存修改</NButton>
        <NButton size="small" @click="cancelEdit">取消</NButton>
        <NButton size="small" text @click="resetOriginal">恢复原参数</NButton>
      </NSpace>
    </div>
    <NSpace v-if="!decided && !editing" :size="8">
      <NButton size="small" type="primary" :loading="deciding" @click="respond('approve')">
        ✓ 批准执行
      </NButton>
      <NButton size="small" secondary :disabled="deciding" @click="startEdit">
        ✏️ {{ modifiedArgs ? '继续修改' : '修改参数' }}
      </NButton>
      <NButton
        v-if="current && !current.alwaysAsk"
        size="small" type="info" secondary :disabled="deciding"
        @click="respond('approve', true)"
      >
        ✓ 批准并记住
      </NButton>
      <NButton size="small" secondary :disabled="deciding" @click="respond('skip')">
        ⏭ 跳过
      </NButton>
      <NButton size="small" type="warning" secondary :disabled="deciding" @click="respond('reject')">
        ✕ 拒绝
      </NButton>
    </NSpace>
    <div v-else-if="decided" class="approval-done">
      {{ decided === 'approve' ? '已批准，执行中…'
        : decided === 'skip' ? '已跳过' : '已拒绝' }}
    </div>
  </div>
</template>

<style scoped>
.approval-card {
  border: 1px solid #f0a020;
  border-radius: 8px;
  padding: 10px 12px;
  background: rgba(240, 160, 32, 0.06);
}
.approval-head {
  font-weight: 600;
  margin-bottom: 6px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.approval-body {
  font-size: 13px;
  margin-bottom: 8px;
  word-break: break-all;
}
.title { font-weight: 600; }
.tool {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  color: var(--text-3);
  margin-left: 6px;
}
.line { margin-top: 3px; }
.reason { color: var(--warning); }
.danger { color: var(--danger); }
.edit-note {
  font-size: 12px;
  color: var(--success);
  margin: 4px 0 8px;
}
.edit-area {
  margin: 6px 0 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.edit-hint {
  font-size: 12px;
  color: var(--text-3);
}
.edit-error {
  color: var(--danger);
  font-size: 12px;
  word-break: break-all;
}
.raw { margin-top: 6px; }
.raw pre {
  max-height: 180px;
  overflow: auto;
  margin: 4px 0 0;
  padding: 6px;
  background: rgba(0, 0, 0, 0.04);
  border-radius: 4px;
  font-size: 12px;
  white-space: pre-wrap;
}
.approval-done {
  font-size: 13px;
  color: var(--text-3);
}
</style>
