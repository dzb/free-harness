<template>
  <NButton size="small" secondary class="ask-agent" @click="askAgent">🤖 问 Agent 解读</NButton>
  <NCard size="small">
    <template #header>
      <div class="card-hdr">
        <span style="font-weight:600">批量评分</span>
        <NSpace :size="6">
          <NTag size="tiny" :bordered="false">{{ batchDate }}</NTag>
          <NButton size="tiny" text @click="$router.push('/')">✕ 关闭</NButton>
        </NSpace>
      </div>
    </template>
    <NTabs type="line" size="small" :value="batchStrategy" @update:value="(v: any) => switchBatchStrategy(v)">
      <NTab name="all">综合 Top 10</NTab>
      <NTab name="value">价值型</NTab>
      <NTab name="momentum">动量型</NTab>
      <NTab name="garp">成长型(GARP)</NTab>
    </NTabs>
    <div style="margin-top:8px">
      <NDataTable size="small" :columns="batchColumns" :data="batchDisplay"
        :loading="batchLoading" :max-height="420" />
    </div>
    <div v-if="batchSummary" style="margin-top:6px;font-size:12px;color:#888">
      全量评分共 {{ batchSummary.totalScored }} 只，每策略 Top 10 | 更新时间 {{ batchDate }}
    </div>
  </NCard>
</template>
<script setup lang="ts">
import { useRouter } from 'vue-router'
import { useBatchRun } from '../composables/useBatchRun'
import { useUiStore } from '../stores/ui'
import { computed, h, ref } from 'vue'
import { NCard, NDataTable, NButton, NSpace, NTag, NTabs, NTab } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'

const uiStore = useUiStore()
const router = useRouter()

/** F3：批量评分状态 → 对话上下文 */
function askAgent() {
  const r = batchResult.value
  const ctx = r
    ? `批量评分刚跑完（策略 ${batchStrategy.value}）。综合结果：${JSON.stringify(r.overall ?? r.summary ?? {}).slice(0, 300)}。帮我解读哪些策略/标的值得关注？`
    : `帮我解释一下批量评分的流程和怎么读结果。`
  uiStore.setChatDraft(ctx)
  router.push('/chat')
}
// 批量评分状态机单源（轮次 2 去重：与 HomeView 共用 useBatchRun；_idx 序号列为本视图需要）
const { batchLoading, batchResult, batchStrategy, batchSummary, batchDate,
        batchColumns, batchDisplay, switchBatchStrategy, runBatch } = useBatchRun({ withIndex: true })

// auto-run on mount
runBatch()
</script>
<style scoped>
@import '../components/agent/agent.css';
</style>
<style scoped>
.card-hdr { display: flex; align-items: center; justify-content: space-between; width: 100%; }
</style>
