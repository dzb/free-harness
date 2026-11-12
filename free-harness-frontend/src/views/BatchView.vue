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
import { useUiStore } from '../stores/ui'
import { computed, h, ref } from 'vue'
import { NCard, NDataTable, NButton, NSpace, NTag, NTabs, NTab } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'

const batchLoading = ref(false)
const batchResult = ref<any>(null)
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
const batchStrategy = ref('all')
const batchSummary = ref<any>(null)
const batchDate = ref('')

const batchColumns: DataTableColumns = [
  { title: '#', key: 'seq', width: 36, render: (_: any, i: number) => i + 1 },
  { title: '代码', key: 'code', width: 72 },
  { title: '名称', key: 'name', width: 84, ellipsis: { tooltip: true } },
  { title: '综合分', key: 'score', width: 68, render: (r: any) => h('span', {
    style: { color: r.score >= 70 ? '#d03050' : r.score >= 60 ? '#f0a020' : '#999', fontWeight: '500' }
  }, r.score?.toFixed?.(1) ?? '-') },
  { title: '信号', key: 'signal', width: 66, render: (r: any) => h(NTag, {
    size: 'tiny', type: r.signal === 'BUY' ? 'success' : r.signal === 'SELL' ? 'error' : 'warning',
    bordered: false
  }, () => r.signal) },
  { title: '技术', key: 'techScore', width: 44, render: (r: any) => r.techScore?.toFixed?.(0) ?? '-' },
  { title: '基本面', key: 'fundamentalScore', width: 56, render: (r: any) => r.fundamentalScore?.toFixed?.(0) ?? '-' },
  { title: '推荐理由', key: 'reason', ellipsis: { tooltip: true } },
]

const batchDisplay = computed(() => {
  if (!batchResult.value) return []
  if (batchStrategy.value === 'all') {
    return (batchResult.value.overall || []).map((s: any, i: number) => ({ ...s, _idx: i + 1 }))
  }
  const pick = batchResult.value.strategies?.find((s: any) => s.strategy === batchStrategy.value)
  return (pick?.picks || []).map((s: any, i: number) => ({ ...s, _idx: i + 1 }))
})

function switchBatchStrategy(v: string) { batchStrategy.value = v }

async function runBatch() {
  if (batchLoading.value) return
  batchLoading.value = true
  batchResult.value = null
  try {
    await fetch('/api/batch/run', { method: 'POST' })
    const r = await fetch('/api/batch/recommendations')
    if (!r.ok) throw new Error('评分失败')
    const data = await r.json()
    batchResult.value = data
    batchDate.value = data.date || new Date().toLocaleDateString('zh-CN')
    batchStrategy.value = 'all'
    const s = await fetch('/api/batch/status')
    if (s.ok) batchSummary.value = await s.json()
  } catch (e: any) {
    alert('批量评分失败: ' + e.message)
  } finally {
    batchLoading.value = false
  }
}

// auto-run on mount
runBatch()
</script>
<style scoped>
@import '../components/agent/agent.css';
</style>
<style scoped>
.card-hdr { display: flex; align-items: center; justify-content: space-between; width: 100%; }
</style>
