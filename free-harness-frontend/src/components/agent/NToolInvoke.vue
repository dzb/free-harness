<script setup lang="ts">
/**
 * 工具调用按钮（前端 agent 化 F1/U1）——按钮 = agent 工具的 UI 投影。
 * 点击 → POST /api/tools/invoke → 结果折叠卡片（JSON 优雅展示 / 文本）。
 * 用户显式点击 = 授权；PermissionEngine DENY 规则服务端仍拦截。
 */
import { computed, ref } from 'vue'
import { NButton, NCollapse, NCollapseItem, useMessage } from 'naive-ui'
import { invokeTool, type InvokeResult } from '../../api/tools'

const props = defineProps<{
  tool: string
  label: string
  args?: Record<string, unknown>
  /** 按钮类型（naive-ui type） */
  type?: 'default' | 'primary' | 'info' | 'success' | 'warning' | 'error'
}>()

const message = useMessage()
const resultTitle = computed(() => {
  if (!result.value) return ''
  return `${result.value.tool} ${pendingApproval.value ? '⏸ 待人工审批' : '✓'} ${result.value.elapsedMs}ms`
})
const loading = ref(false)
const result = ref<InvokeResult | null>(null)
const showResult = ref(false)
/** fail-closed 语义：写工具返回"待人工审批"文本 = 未执行，标题不给 ✓（审计 P1-3） */
const pendingApproval = ref(false)

async function run() {
  loading.value = true
  showResult.value = false
  try {
    result.value = await invokeTool(props.tool, props.args ?? {})
    pendingApproval.value = (result.value.result ?? '').startsWith('待人工审批')
    showResult.value = true
  } catch (e) {
    message.error(e instanceof Error ? e.message : String(e))
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="tool-invoke">
    <NButton :type="type ?? 'default'" size="small" :loading="loading" @click="run">
      {{ label }}
    </NButton>
    <NCollapse v-if="showResult && result" display-directive="show" class="result">
      <NCollapseItem :title="resultTitle" name="r">
        <pre v-if="result.parsedJson && Object.keys(result.parsedJson).length" class="json">{{
          JSON.stringify(result.parsedJson, null, 2)
        }}</pre>
        <pre v-else class="text">{{ result.result }}</pre>
      </NCollapseItem>
    </NCollapse>
  </div>
</template>

<style scoped>
.tool-invoke {
  display: inline-flex;
  align-items: flex-start;
  gap: 8px;
}
.result {
  min-width: 320px;
  max-width: 640px;
}
.json,
.text {
  margin: 0;
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 280px;
  overflow: auto;
}
</style>
