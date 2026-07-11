<template>
  <NCard size="small" class="card-diagnosis">
    <template #header>
      <div style="display:flex;align-items:center;gap:12px">
        <span style="font-weight:600">AI 诊股进度</span>
        <span v-if="loading" style="font-size:13px;color:#f0a020;font-weight:700">
          {{ progress }}%
        </span>
        <span v-else style="font-size:13px;color:#18a058;font-weight:700">
          完成 ✓
        </span>
        <span v-if="loading" style="margin-left:auto;font-size:11px;color:#555">
          {{ label }}
        </span>
        <NButton
          v-if="!loading"
          text
          size="tiny"
          type="primary"
          style="margin-left:auto"
          @click="$emit('toggle-expand')"
        >
          {{ expanded ? '← 收起进度' : '← 展开进度' }}
        </NButton>
      </div>
    </template>

    <div v-if="loading || expanded" class="diag-timeline">
      <div
        v-for="(p, i) in phases"
        :key="i"
        class="phase-item"
        :class="{
          done: p.done,
          active: p.active,
          pending: !p.done && !p.active
        }"
      >
        <div class="phase-indicator">
          <span v-if="p.done" class="phase-icon">✓</span>
          <span v-else-if="p.active" class="phase-icon spinner">⟳</span>
          <span v-else class="phase-icon">○</span>
        </div>
        <div class="phase-content">
          <div class="phase-title">{{ p.title }}</div>
          <div v-if="p.detail" class="phase-detail">{{ p.detail }}</div>
        </div>
      </div>
    </div>
  </NCard>
</template>

<script setup lang="ts">
import { NCard, NButton } from 'naive-ui'

interface Phase {
  title: string
  detail?: string
  done: boolean
  active: boolean
}

interface Props {
  loading: boolean
  progress: number
  label: string
  phases: Phase[]
  expanded: boolean
}

defineProps<Props>()

defineEmits<{
  'toggle-expand': []
}>()
</script>

<style scoped>
.card-diagnosis {
  margin-bottom: 12px;
}

.diag-timeline {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.phase-item {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 8px;
  border-radius: 6px;
  transition: all 0.3s;
}

.phase-item.active {
  background: rgba(24, 160, 88, 0.08);
}

.phase-item.done {
  opacity: 0.7;
}

.phase-indicator {
  flex-shrink: 0;
  width: 24px;
  height: 24px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.phase-icon {
  font-size: 16px;
  font-weight: bold;
}

.phase-item.done .phase-icon {
  color: #18a058;
}

.phase-item.active .phase-icon {
  color: #f0a020;
}

.phase-item.pending .phase-icon {
  color: #d0d0d0;
}

.spinner {
  animation: spin 1s linear infinite;
}

@keyframes spin {
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}

.phase-content {
  flex: 1;
  min-width: 0;
}

.phase-title {
  font-weight: 600;
  font-size: 14px;
  margin-bottom: 2px;
}

.phase-detail {
  font-size: 12px;
  color: #666;
  opacity: 0.85;
}
</style>
