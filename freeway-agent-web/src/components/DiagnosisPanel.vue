<template>
  <NCard v-if="diagnosis" size="small" class="diagnosis-result">
    <template #header>
      <div style="display:flex;align-items:center;gap:12px">
        <span style="font-weight:600">{{ diagnosis.code }} {{ diagnosis.name }}</span>
        <NTag
          :type="decisionTagType"
          size="small"
          :bordered="false"
          style="font-weight:600"
        >
          {{ diagnosis.decision }}
        </NTag>
        <span style="margin-left:auto;font-size:12px;color:#888">
          {{ formatTime(diagnosis.timestamp) }}
        </span>
      </div>
    </template>

    <!-- Summary -->
    <div class="diagnosis-section">
      <div class="section-title">💡 核心观点</div>
      <div class="section-content">{{ diagnosis.summary }}</div>
    </div>

    <!-- Analyst Reports -->
    <div class="diagnosis-section" v-if="diagnosis.analystReports?.length">
      <div class="section-title">📊 分析师报告</div>
      <NCollapse>
        <NCollapseItem
          v-for="(report, i) in diagnosis.analystReports"
          :key="i"
          :title="report.name"
        >
          <div class="report-content">{{ report.content }}</div>
        </NCollapseItem>
      </NCollapse>
    </div>

    <!-- Debate -->
    <div class="diagnosis-section" v-if="diagnosis.debate">
      <div class="section-title">🎯 多空辩论</div>
      <div class="debate-content">{{ diagnosis.debate }}</div>
    </div>

    <!-- Risk -->
    <div class="diagnosis-section" v-if="diagnosis.risk">
      <div class="section-title">⚠️ 风险提示</div>
      <div class="risk-content">{{ diagnosis.risk }}</div>
    </div>

    <!-- Memory -->
    <div class="diagnosis-section" v-if="diagnosis.memory">
      <div class="section-title">🧠 记忆反思</div>
      <div class="memory-content">{{ diagnosis.memory }}</div>
    </div>
  </NCard>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { NCard, NTag, NCollapse, NCollapseItem } from 'naive-ui'

interface AnalystReport {
  name: string
  content: string
}

interface Diagnosis {
  code: string
  name: string
  decision: string
  summary: string
  timestamp: number
  analystReports?: AnalystReport[]
  debate?: string
  risk?: string
  memory?: string
}

interface Props {
  diagnosis: Diagnosis | null
}

const props = defineProps<Props>()

const decisionTagType = computed(() => {
  const decision = props.diagnosis?.decision
  if (decision?.includes('买入')) return 'success'
  if (decision?.includes('卖出')) return 'error'
  if (decision?.includes('观望')) return 'warning'
  return 'default'
})

const formatTime = (timestamp: number) => {
  return new Date(timestamp).toLocaleString('zh-CN')
}
</script>

<style scoped>
.diagnosis-result {
  margin-top: 12px;
}

.diagnosis-section {
  margin-bottom: 16px;
}

.diagnosis-section:last-child {
  margin-bottom: 0;
}

.section-title {
  font-weight: 600;
  font-size: 14px;
  margin-bottom: 8px;
  color: #333;
}

.section-content,
.report-content,
.debate-content,
.risk-content,
.memory-content {
  font-size: 13px;
  line-height: 1.6;
  color: #555;
  white-space: pre-wrap;
}

.risk-content {
  color: #d03050;
}
</style>
