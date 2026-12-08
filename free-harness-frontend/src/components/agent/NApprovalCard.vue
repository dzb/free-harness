<script setup lang="ts">
/**
 * HITL 审批卡（前端 agent 化 F1）——agent 请批工具调用时的交互卡片。
 *
 * <p>2026-12 审批 v2：一批多张卡时逐张展示；每张决定后若本批仍有未决卡，
 * 服务端返回 APPROVAL_REQUEST（剩余卡），组件原地切到下一张，全部决策齐备
 * 才把最终续跑响应 emit 给父组件。
 */
import { computed, ref } from 'vue'
import { NButton, NSpace, NTag, useMessage } from 'naive-ui'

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
  batchId?: string
  cards?: ApprovalCard[]
  /** 兼容 v1 单卡协议 */
  toolCallId?: string
  toolName?: string
  toolArgsJson?: string
}>()

const emit = defineEmits<{
  (e: 'responded', payload: Record<string, any>): void
}>()

const message = useMessage()
const deciding = ref(false)
const decided = ref<'approve' | 'reject' | 'skip' | null>(null)
const localCards = ref<ApprovalCard[]>(normalize(props))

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

async function respond(decision: 'approve' | 'reject' | 'skip', remember = false) {
  if (deciding.value || !current.value) return
  deciding.value = true
  decided.value = decision
  try {
    const body: Record<string, any> = {
      sessionId: props.sessionId,
      toolCallId: callId.value,
      decision,
    }
    if (remember && decision === 'approve') body.remember = true
    const r = await fetch('/api/chat/hitl/respond', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    })
    if (!r.ok) {
      const detail = await r.json().catch(() => ({}))
      throw new Error(detail.error || `HTTP ${r.status}`)
    }
    const data = await r.json()
    if (data?.type === 'APPROVAL_REQUEST') {
      const next = normalize({
        ...props,
        cards: data.cards,
        toolCallId: data.toolCallId,
        toolName: data.toolName,
        toolArgsJson: data.toolArgsJson,
      })
      if (next.length) {
        // 本批还有未决卡：原地切换，不打扰父组件的消息列表
        localCards.value = next
        deciding.value = false
        decided.value = null
        message.info(`还剩 ${next.length} 张待批准`)
        return
      }
    }
    message.success(decision === 'approve'
      ? (remember ? '已批准并记住同类操作' : '已批准，agent 继续执行')
      : decision === 'skip' ? '已跳过' : '已拒绝')
    emit('responded', data)
  } catch (e) {
    message.error(e instanceof Error ? e.message : String(e))
    deciding.value = false
    decided.value = null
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
    <NSpace v-if="!decided" :size="8">
      <NButton size="small" type="primary" :loading="deciding" @click="respond('approve')">
        ✓ 批准执行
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
    <div v-else class="approval-done">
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
  color: #888;
  margin-left: 6px;
}
.line { margin-top: 3px; }
.reason { color: #a06a00; }
.danger { color: #d03050; }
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
  color: #888;
}
</style>
