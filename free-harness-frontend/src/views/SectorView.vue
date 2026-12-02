<template>
  <div class="page">
  <div style="margin-bottom: 8px">
    <NButton size="small" secondary @click="askAgent">🤖 问 Agent 解读</NButton>
  </div>
  <SectorPanel />
  <div style="margin-top: 16px"><SectorTrendPanel /></div>
  </div>
</template>
<script setup lang="ts">
import SectorPanel from '../components/SectorPanel.vue'
import SectorTrendPanel from '../components/SectorTrendPanel.vue'
// F3：板块视图对话入口（板块数据在 agent 侧工具可达，上下文只表达用户位置）
import { useRouter } from 'vue-router'
import { useUiStore } from '../stores/ui'
import { NButton } from 'naive-ui'
const uiStore = useUiStore()
const router = useRouter()
function askAgent() {
  uiStore.setChatDraft('我刚在看板块加速榜，帮我解读当前板块轮动：哪些板块在加速、资金面支持吗？')
  router.push('/chat')
}
</script>
