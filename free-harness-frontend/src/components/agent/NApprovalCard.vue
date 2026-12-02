<script setup lang="ts">
/**
 * HITL 审批卡（前端 agent 化 F1）——agent 请批工具调用时的交互卡片。
 * 批准/拒绝 → POST /api/chat/hitl/respond → 父组件以恢复响应续跑对话。
 */
import { ref } from 'vue'
import { NButton, NCode, NSpace, useMessage } from 'naive-ui'

const props = defineProps<{
  sessionId: string
  toolCallId: string
  toolName: string
  toolArgsJson: string
}>()

const emit = defineEmits<{
  (e: 'responded', payload: Record<string, any>): void
}>()

const message = useMessage()
const deciding = ref(false)
const decided = ref<'allow' | 'deny' | null>(null)

async function respond(decision: 'allow' | 'deny') {
  if (deciding.value) return
  deciding.value = true
  decided.value = decision
  try {
    const r = await fetch('/api/chat/hitl/respond', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        toolCallId: props.toolCallId,
        decision,
        sessionId: props.sessionId,
      }),
    })
    if (!r.ok) throw new Error(`HTTP ${r.status}`)
    const data = await r.json()
    message.success(decision === 'allow' ? '已批准，agent 继续执行' : '已拒绝')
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
    <div class="approval-head">⏸️ 工具调用待批准</div>
    <div class="approval-body">
      <div>工具：<NCode :code="toolName" language="text" /></div>
      <div v-if="toolArgsJson && toolArgsJson !== '{}'" class="args">
        参数：<NCode :code="toolArgsJson" language="json" word-wrap />
      </div>
    </div>
    <NSpace v-if="!decided" :size="8">
      <NButton size="small" type="primary" :loading="deciding" @click="respond('allow')">
        ✓ 批准执行
      </NButton>
      <NButton size="small" type="warning" secondary :disabled="deciding" @click="respond('deny')">
        ✕ 拒绝
      </NButton>
    </NSpace>
    <div v-else class="approval-done">{{ decided === 'allow' ? '已批准，执行中…' : '已拒绝' }}</div>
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
}
.approval-body {
  font-size: 13px;
  margin-bottom: 8px;
  word-break: break-all;
}
.args {
  margin-top: 4px;
}
.approval-done {
  font-size: 13px;
  color: #888;
}
</style>
