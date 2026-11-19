<script setup lang="ts">
/**
 * 全局状态条（docs/first-run.md §8）。
 *
 * **零门禁**：它只是状态显示，永不阻断界面。
 * 可见条件：LLM 未配置（提示去设置），或后台全量补数 scheduled/running，或数据仍在准备。
 * 数据全部来自服务端 /api/boot/status（刷新/重连可恢复），不本地计时。
 */
import { computed, onMounted, onBeforeUnmount, ref } from 'vue'
import { useRoute } from 'vue-router'
import { overallPercent, useBootStore } from '../../stores/boot'

const boot = useBootStore()
const route = useRoute()
const expanded = ref(false)

const llmMissing = computed(() => !!boot.status && !boot.status.llm?.configured)

const visible = computed(() => {
  if (route.path === '/setup') return false
  const st = boot.status
  if (!st) return false
  if (llmMissing.value) return true            // 未配置 LLM：常驻提示，但不拦路
  if (!st.ready) return true
  return st.background?.stage === 'running' || st.background?.stage === 'scheduled'
})

const percent = computed(() => overallPercent(boot.status?.phases))

const label = computed(() => {
  const st = boot.status
  if (!st) return ''
  if (llmMissing.value) return 'LLM 未配置 · 去设置'
  if (!st.ready) {
    return st.stage === 'collecting'
      ? `正在准备自选数据… ${percent.value}%`
      : '首次启动准备未完成'
  }
  if (st.background?.stage === 'running') return `后台补齐全市场数据… ${percent.value}%`
  return '后台补数排队中'
})

onMounted(async () => {
  await boot.fetchStatus()
  const st = boot.status
  if (st && (!st.ready || st.background?.stage === 'running' || st.background?.stage === 'scheduled')) {
    boot.ensurePolling()
  }
})

onBeforeUnmount(() => boot.stopPolling())
</script>

<template>
  <div v-if="visible" class="boot-bar">
    <span class="dot" :class="{ warn: !boot.status?.ready }"></span>
    <span class="txt">{{ label }}</span>
    <router-link :to="{ path: '/setup', query: { from: route.fullPath } }" class="link">
      {{ llmMissing || !boot.status?.ready ? '去设置 →' : '查看准备进度 →' }}
    </router-link>
    <button class="toggle" @click="expanded = !expanded">{{ expanded ? '收起' : '详情' }}</button>
    <div v-if="expanded" class="detail">
      <span>阶段：{{ boot.status?.stage }} · 自选 {{ boot.activeWatchlist.length }} 只</span>
      <span v-if="boot.status?.sinceDate">深度起点：{{ boot.status.sinceDate }}</span>
      <span v-if="boot.status?.background">
        后台：{{ boot.status.background.stage }}<template v-if="boot.status.background.sinceDate">（{{ boot.status.background.sinceDate }} 起）</template>
      </span>
      <span v-if="boot.status?.error" class="err">{{ boot.status.error }}</span>
    </div>
  </div>
</template>

<style scoped>
.boot-bar {
  display: flex; align-items: center; gap: 10px; flex-wrap: wrap;
  padding: 5px 16px; font-size: 12px;
  background: rgba(240, 160, 32, 0.08);
  border-bottom: 1px solid rgba(240, 160, 32, 0.25);
  color: #d8b06a;
}
.dot { width: 8px; height: 8px; border-radius: 50%; background: #18a058; flex: none; }
.dot.warn { background: #f0a020; }
.txt { flex: 1; min-width: 140px; }
.link { color: #f0a020; text-decoration: none; }
.toggle { background: none; border: none; color: #888; cursor: pointer; font-size: 12px; padding: 0; }
.detail { flex-basis: 100%; display: flex; gap: 14px; flex-wrap: wrap; color: #8a8a99; padding-top: 2px; }
.detail .err { color: #d03050; }
</style>
