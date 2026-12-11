<script setup lang="ts">
/**
 * 工具轨迹卡（前端 agent 化 F1）——agent 用了什么工具/参数/结果摘要，折叠时间线。
 */
import { ref } from 'vue'
import { NCollapse, NCollapseItem } from 'naive-ui'

export interface ToolUseItem {
  tool: string
  argsSummary: string
  resultSummary: string
  elapsedMs: number
  isError?: boolean
  title?: string
  argsView?: string
}

defineProps<{ tools: ToolUseItem[] }>()
const openNames = ref<string[]>([])
</script>

<template>
  <NCollapse v-if="tools?.length" v-model:expanded-names="openNames"
    display-directive="show" class="tool-trace">
    <NCollapseItem :title="`🔧 工具轨迹（${tools.length} 次调用）`" name="t">
      <div v-for="(t, i) in tools" :key="i" class="trace-item">
        <div class="trace-head">
          <span class="trace-tool">{{ t.title || t.tool }}</span>
          <span v-if="t.elapsedMs >= 0" class="trace-ms">{{ t.elapsedMs }}ms</span>
          <span v-if="t.isError" class="trace-error">失败</span>
        </div>
        <div v-if="t.argsView || (t.argsSummary && t.argsSummary !== 'null')" class="trace-args">{{ t.argsView || t.argsSummary }}</div>
        <div v-if="t.resultSummary" class="trace-result">{{ t.resultSummary }}</div>
      </div>
    </NCollapseItem>
  </NCollapse>
</template>

<style scoped>
.tool-trace {
  margin: 4px 0;
  font-size: 12px;
}
.trace-item {
  padding: 4px 0;
  border-bottom: 1px dashed rgba(128, 128, 128, 0.2);
}
.trace-item:last-child {
  border-bottom: none;
}
.trace-head {
  display: flex;
  justify-content: space-between;
  gap: 8px;
}
.trace-tool {
  font-weight: 600;
}
.trace-ms {
  color: var(--text-3);
}
.trace-error {
  color: var(--danger, #d03050);
  font-weight: 600;
}
.trace-args,
.trace-result {
  color: var(--text-3);
  white-space: pre-wrap;
  word-break: break-all;
  max-height: 60px;
  overflow: hidden;
}
</style>
