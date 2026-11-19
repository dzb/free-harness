<template>
  <NConfigProvider :theme="uiStore.currentTheme" :theme-overrides="{
    Card: { borderColor: uiStore.isLight ? '#333' : undefined },
  }" :locale="zhCN" :date-locale="dateZhCN">
    <NMessageProvider placement="top" :container-style="{ top: '62px' }">
      <div class="app" :class="{ 'light-mode': uiStore.isLight }">
        <AppHeader />
        <BootStatusBar />
        <NLayoutContent>
          <router-view v-slot="{ Component, route }">
            <keep-alive>
              <component :is="Component" v-if="route.meta?.keepAlive" :key="route.path" />
            </keep-alive>
            <component :is="Component" v-if="!route.meta?.keepAlive" :key="route.path" />
          </router-view>
        </NLayoutContent>
      </div>
    </NMessageProvider>
  </NConfigProvider>
</template>

<script setup lang="ts">
import { onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { NConfigProvider, NMessageProvider, NLayoutContent } from 'naive-ui'
import { zhCN, dateZhCN } from 'naive-ui'
import { useUiStore } from './stores/ui'
import { useNotificationStore } from './stores/notification'
import { useMarketStore } from './stores/market'
import { useBootStore } from './stores/boot'
import AppHeader from './components/layout/AppHeader.vue'
import BootStatusBar from './components/layout/BootStatusBar.vue'

const uiStore = useUiStore()
const notifStore = useNotificationStore()
const marketStore = useMarketStore()
const bootStore = useBootStore()
const router = useRouter()

onMounted(async () => {
  marketStore.fetchQuotes('CN')
  notifStore.connectEvents()
  // 首启门禁：数据未就绪 → 准备页（接口不可达时 fail-open，不阻断界面）
  await bootStore.fetchStatus()
  if (bootStore.status && !bootStore.ready && router.currentRoute.value.path !== '/setup') {
    router.replace({
      path: '/setup',
      query: { from: router.currentRoute.value.fullPath },
    })
  }
})
</script>

<style>
/* 全局 border-box: 缺它时 .main-grid 的 height:100%+padding:8px 恒比视口高 16px,
   layout 滚动容器微溢出 → 与面板自身 overflow 叠成双滚动条(联调截图根因) */
*, *::before, *::after { box-sizing: border-box; }
html, body { height: 100%; overflow: hidden; }
body { margin: 0; background: #101014; color: #ccc; }
.app { height: 100vh; overflow: hidden; display: flex; flex-direction: column; }
/* naive-ui 渲染的是 .n-layout + .n-layout-scroll-container(旧选择器 .n-layout-content
   从未命中 → flex 高度链断裂 → layout 内部容器溢出视口, 与面板自带 overflow 叠成双滚动条) */
.app .n-layout { flex: 1; min-height: 0; }
.app .n-layout-scroll-container { overflow-y: auto; }
.hdr { display: flex; align-items: center; justify-content: space-between; padding: 0 16px; height: 52px; }
.hdr-l { display: flex; align-items: center; gap: 8px; }
.hdr h2 { margin: 0; font-size: 16px; font-weight: 700; white-space: nowrap; }
.hdr-tabs { margin-left: 8px; }
.card-hdr { display: flex; align-items: center; justify-content: space-between; width: 100%; }
.bt-metrics { display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 6px; }
.bt-metric { background: #1a1a2e; border-radius: 4px; padding: 6px 8px; display: flex; flex-direction: column; align-items: center; }
.bt-label { font-size: 11px; color: #888; }
.bt-val { font-size: 14px; font-weight: 700; }
.bt-val.up { color: #d03050; }
.bt-val.down { color: #18a058; }
.hdr-health { display: inline-flex; align-items: center; gap: 6px; margin-left: 24px; }
.health-dot { width: 8px; height: 8px; border-radius: 50%; background: #555; flex-shrink: 0; }
.health-dot.ok { background: #18a058; }
.health-dot.warn { background: #d4a017; }
.health-dot.fail { background: #d03050; }
.health-item { display: inline-flex; align-items: center; font-size: 10px; margin: 0 3px; }
.health-item.ok { color: #18a058; }
.health-item.fail { color: #d03050; }
.main-grid { display: grid; grid-template-columns: minmax(360px, 0.85fr) minmax(420px, 1.5fr); gap: 8px; padding: 8px; height: 100%; }
.left-panel { min-width: 0; overflow-y: auto; }
.right-panel { min-width: 0; overflow-y: auto; display: flex; flex-direction: column; gap: 10px; }
.card-full { height: 100%; display: flex; flex-direction: column; }
.card-full .n-card__content { flex: 1; overflow: auto; }
.card-full .n-card__content { padding: 0; flex: 1; overflow: auto; }
.card-full .n-data-table { font-size: 14px; table-layout: fixed; width: 100%; }
.card-full .n-data-table-th { padding: 5px 8px !important; font-size: 13px; font-weight: 600; white-space: nowrap; }
.card-full .n-data-table-td { padding: 4px 8px !important; line-height: 1.6; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.notif-stack { position: fixed; bottom: 12px; right: 12px; z-index: 9999; display: flex; flex-direction: column; gap: 4px; max-width: 320px; }
.notif-item { font-size: 12px; padding: 6px 10px; border-radius: 6px; background: #1a1a2e; border: 1px solid #2a2a3e; color: #ccc; line-height: 1.4; }
.notif-item.notif-warn { border-color: #d0305040; background: #d0305010; color: #e08080; }
.notif-item.notif-ok { border-color: #18a05840; background: #18a05810; color: #80d0a0; }
:deep(.row-selected td) { background: #a0a0e010 !important; }
.card-placeholder { flex: 1; display: flex; align-items: center; justify-content: center; }
.chart-label { font-size: 12px; color: #a0a0e0; }
.light-mode .health-dot.fail { background: #C03020; }
.light-mode .health-dot.warn { background: #B8960F; }
.light-mode .health-dot.ok { background: #3A8D34; }
.light-mode .main-grid { height: 100%; }
.light-mode .notif-item { background: #FFF8F2; border: 2px solid #222; color: #111; font-weight: 500; }
.light-mode .notif-item.notif-warn { border-color: #C03020; background: #C0503C10; color: #801010; }
.light-mode .notif-item.notif-ok { border-color: #5A8D34; background: #7A9D5410; color: #3A5D14; }
.light-mode :deep(.row-selected td) { background: #F0C06020 !important; }
.light-mode .bt-metric { background: #f5f5f5; }
.light-mode { --n-card-border: 2px solid #555; }
@media print { .no-print { display: none !important; } }
</style>
