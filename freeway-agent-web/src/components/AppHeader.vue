<template>
  <div class="app-header">
    <div class="hdr-l">
      <h2>Freeway Agent</h2>
      <NTabs
        type="bar"
        :value="activeMarket"
        @update:value="handleMarketSwitch"
        size="small"
        class="hdr-tabs"
      >
        <NTab name="CN" :disabled="diagLoading">A股</NTab>
        <NTab name="US" :disabled="diagLoading">美股</NTab>
        <NTab name="HK" :disabled="diagLoading">港股</NTab>
      </NTabs>
      <HealthIndicator :healthTopics="healthTopics" />
    </div>
    <NSpace align="center" :size="8">
      <NInput
        v-model:value="diagCode"
        :placeholder="diagPlaceholder"
        style="width:120px"
        size="small"
        :disabled="diagLoading"
        @keyup.enter="handleDiagnosis"
      />
      <NSelect
        v-model:value="diagMode"
        :options="diagModeOptions"
        size="tiny"
        style="width:60px"
      />
      <NSelect
        v-model:value="investStyle"
        :options="investStyleOptions"
        size="tiny"
        style="width:80px"
      />
      <NButton
        @click="handleDiagnosis"
        :loading="diagLoading"
        :disabled="diagLoading || chatMode"
        size="small"
        type="primary"
      >
        诊股
      </NButton>
      <NButton
        v-if="diagLoading"
        @click="handleCancel"
        size="small"
        type="warning"
        secondary
      >
        ✕ 取消
      </NButton>
      <NButton
        @click="$emit('toggle-theme')"
        size="small"
        secondary
        :title="isLight ? '切暗色' : '切日间'"
      >
        {{ isLight ? '☀' : '☾' }}
      </NButton>
      <NButton
        @click="$emit('toggle-chat')"
        :type="chatMode ? 'warning' : 'default'"
        size="small"
        secondary
      >
        {{ chatMode ? '← 返回' : '对话' }}
      </NButton>
      <NButton
        @click="$emit('refresh')"
        :loading="loading"
        :disabled="diagLoading"
        size="small"
      >
        刷新
      </NButton>
      <NButton
        @click="$emit('collect')"
        size="small"
        secondary
        :disabled="diagLoading"
        v-if="activeMarket==='CN'"
      >
        采集
      </NButton>
      <NotificationStack :notifications="notifications" />
    </NSpace>
  </div>
</template>

<script setup lang="ts">
import { NTabs, NTab, NSpace, NInput, NSelect, NButton } from 'naive-ui'
import HealthIndicator from './HealthIndicator.vue'
import NotificationStack from './NotificationStack.vue'

interface Props {
  activeMarket: string
  diagLoading: boolean
  loading: boolean
  chatMode: boolean
  isLight: boolean
  diagPlaceholder: string
  diagCode: string
  diagMode: string
  investStyle: string
  diagModeOptions: any[]
  investStyleOptions: any[]
  healthTopics: any[]
  notifications: any[]
}

const props = defineProps<Props>()

const emit = defineEmits<{
  'market-switch': [value: string]
  'diagnosis': [code: string]
  'cancel': []
  'toggle-theme': []
  'toggle-chat': []
  'refresh': []
  'collect': []
}>()

const handleMarketSwitch = (value: string) => {
  emit('market-switch', value)
}

const handleDiagnosis = () => {
  emit('diagnosis', props.diagCode)
}

const handleCancel = () => {
  emit('cancel')
}
</script>

<style scoped>
.app-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
}

.hdr-l {
  display: flex;
  align-items: center;
  gap: 16px;
}

.hdr-l h2 {
  margin: 0;
  font-size: 18px;
  font-weight: 600;
}

.hdr-tabs {
  margin-left: 12px;
}
</style>
