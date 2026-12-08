<template>
  <NConfigProvider :theme="uiStore.currentTheme" :theme-overrides="uiStore.themeOverrides"
    :locale="zhCN" :date-locale="dateZhCN">
    <NMessageProvider placement="top" :container-style="{ top: '70px' }">
      <NDialogProvider>
        <div class="app" :class="{ 'light-mode': uiStore.isLight }" :style="uiStore.accentCssVars">
          <AppHeader />
          <BootStatusBar />
          <ShortcutHost />
          <NLayoutContent>
            <router-view v-slot="{ Component, route }">
              <keep-alive>
                <component :is="Component" v-if="route.meta?.keepAlive" :key="route.path" />
              </keep-alive>
              <component :is="Component" v-if="!route.meta?.keepAlive" :key="route.path" />
            </router-view>
          </NLayoutContent>
        </div>
      </NDialogProvider>
    </NMessageProvider>
  </NConfigProvider>
</template>

<script setup lang="ts">
import { onMounted, watchEffect } from 'vue'
import { NConfigProvider, NMessageProvider, NDialogProvider, NLayoutContent } from 'naive-ui'
import { zhCN, dateZhCN } from 'naive-ui'
import { useUiStore } from './stores/ui'
import { useNotificationStore } from './stores/notification'
import { useMarketStore } from './stores/market'
import { useBootStore } from './stores/boot'
import AppHeader from './components/layout/AppHeader.vue'
import BootStatusBar from './components/layout/BootStatusBar.vue'
import ShortcutHost from './components/layout/ShortcutHost.vue'

const uiStore = useUiStore()
const notifStore = useNotificationStore()
const marketStore = useMarketStore()
const bootStore = useBootStore()

watchEffect(() => {
  const light = uiStore.isLight
  const root = document.documentElement
  root.classList.toggle('light-mode', light)
  root.style.colorScheme = light ? 'light' : 'dark'
  // html 背景在 .app 之外，单独跟随主题，避免切亮色时首屏闪黑
  root.style.background = light ? '#f4f6f9' : '#0b0f15'
})

onMounted(async () => {
  marketStore.fetchQuotes('CN')
  notifStore.connectEvents()
  // 零门禁（2026-11-19 设计变更）：数据/密钥都不阻断界面——
  // /api/boot/status 只喂顶部状态条；llm 未配置时状态条提示「去设置」。
  await bootStore.fetchStatus()
})
</script>

<style>
/* ── 设计令牌：深/浅两套语义色（Naive 组件在 theme.ts 同口径） ── */
:root,
.app {
  --bg: #0b0f15;
  --surface: #121823;
  --surface-2: #171f2c;
  --surface-3: #1d2736;
  --border: #263141;
  --border-strong: #334258;
  --text: #e8edf5;
  --text-2: #9aa7ba;
  --text-3: #6b7a8f;
  --accent: #5b8cff;
  --accent-soft: rgba(91, 140, 255, 0.14);
  --success: #23b26d;
  --success-soft: rgba(35, 178, 109, 0.12);
  --danger: #ef5b5b;
  --danger-soft: rgba(239, 91, 91, 0.12);
  --warning: #e0a458;
  --warning-soft: rgba(224, 164, 88, 0.12);
  --shadow: 0 1px 2px rgba(0, 0, 0, .35), 0 10px 30px rgba(0, 0, 0, .18);
  --radius: 12px;
  --radius-sm: 8px;
  --font: Inter, "SF Pro Text", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", system-ui, sans-serif;
}

.app.light-mode {
  --bg: #f4f6f9;
  --surface: #ffffff;
  --surface-2: #f7f9fc;
  --surface-3: #eef2f8;
  --border: #e2e8f0;
  --border-strong: #cbd5e1;
  --text: #1b2432;
  --text-2: #5b6778;
  --text-3: #8b97a8;
  --accent: #2f6bff;
  --accent-soft: rgba(47, 107, 255, 0.10);
  --success: #12945a;
  --success-soft: rgba(18, 148, 90, 0.10);
  --danger: #d64545;
  --danger-soft: rgba(214, 69, 69, 0.10);
  --warning: #b7791f;
  --warning-soft: rgba(183, 121, 31, 0.10);
  --shadow: 0 1px 2px rgba(16, 24, 40, .04), 0 8px 24px rgba(16, 24, 40, .06);
}

*, *::before, *::after { box-sizing: border-box; }
html, body { height: 100%; overflow: hidden; }
html { background: #0b0f15; }
html.light-mode { background: var(--bg); }
body {
  margin: 0;
  background: var(--bg);
  color: var(--text);
  font-family: var(--font);
  font-size: 13px;
  -webkit-font-smoothing: antialiased;
  text-rendering: optimizeLegibility;
}
::selection { background: var(--accent-soft); }

.app { height: 100vh; overflow: hidden; display: flex; flex-direction: column; background: var(--bg); color: var(--text); }
.app .n-layout { flex: 1; min-height: 0; background: var(--bg); }
.app .n-layout-scroll-container { overflow-y: auto; scrollbar-gutter: stable; }
.app .n-layout-content { background: var(--bg); }

/* 滚动条：深色下不刺眼，浅色下不突兀 */
.app *::-webkit-scrollbar { width: 8px; height: 8px; }
.app *::-webkit-scrollbar-thumb { background: var(--border-strong); border-radius: 8px; border: 2px solid var(--bg); }
.app *::-webkit-scrollbar-thumb:hover { background: var(--text-3); }
.app *::-webkit-scrollbar-track { background: transparent; }

/* ── 卡片与表格：统一圆角、留白和分隔 ── */
.n-card { box-shadow: none; transition: border-color .16s ease, background .16s ease; }
.n-card:hover { border-color: var(--border-strong); }
.n-card > .n-card-header { border-bottom: 1px solid var(--border); padding-bottom: 10px; }
.n-card > .n-card-header .n-card-header__main { color: var(--text); letter-spacing: .01em; }
.n-card > .n-card__content { padding-top: 12px; }
.n-data-table .n-data-table-th { font-size: 11px; letter-spacing: .04em; text-transform: uppercase; }
.n-data-table .n-data-table-tr:hover .n-data-table-td { background: var(--surface-2) !important; }
.n-empty { --n-icon-color: var(--text-3); }
.n-empty .n-empty__description { color: var(--text-3); font-size: 12px; }
.n-empty .n-empty__icon { opacity: .55; }

/* ── 页面骨架 ── */
.page { max-width: 1320px; margin: 0 auto; padding: 20px; }
.page-narrow { max-width: 980px; }
.main-grid {
  display: grid;
  grid-template-columns: minmax(360px, 420px) minmax(0, 1fr);
  gap: 16px;
  padding: 16px 20px 24px;
  max-width: 1680px;
  margin: 0 auto;
  width: 100%;
  height: 100%;
}
.left-panel { min-width: 0; overflow-y: auto; display: flex; flex-direction: column; }
.right-panel { min-width: 0; overflow-y: auto; display: flex; flex-direction: column; gap: 16px; }
.card-full { height: 100%; display: flex; flex-direction: column; }
.card-full .n-card__content { flex: 1; overflow: auto; padding: 0; }
.card-full .n-data-table { font-size: 13px; table-layout: fixed; width: 100%; }
.card-full .n-data-table-th { padding: 7px 10px !important; white-space: nowrap; }
.card-full .n-data-table-td { padding: 6px 10px !important; line-height: 1.55; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.card-placeholder { min-height: 170px; display: flex; align-items: center; justify-content: center; border-style: dashed !important; background: transparent !important; }
.card-placeholder .n-card__content { padding: 0 !important; }
.card-hdr { display: flex; align-items: center; justify-content: space-between; width: 100%; gap: 12px; }

/* ── 小部件 ── */
.notif-stack { position: fixed; bottom: 16px; right: 16px; z-index: 9999; display: flex; flex-direction: column; gap: 6px; max-width: 340px; }
.notif-item { font-size: 12px; padding: 8px 12px; border-radius: 10px; background: var(--surface-2); border: 1px solid var(--border); color: var(--text-2); line-height: 1.5; box-shadow: var(--shadow); }
.notif-item.notif-warn { border-color: color-mix(in srgb, var(--danger) 45%, transparent); background: var(--danger-soft); color: var(--danger); }
.notif-item.notif-ok { border-color: color-mix(in srgb, var(--success) 45%, transparent); background: var(--success-soft); color: var(--success); }
.bt-metrics { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; }
.bt-metric { background: var(--surface-2); border: 1px solid var(--border); border-radius: 10px; padding: 8px 10px; display: flex; flex-direction: column; align-items: center; gap: 2px; }
.bt-label { font-size: 11px; color: var(--text-3); }
.bt-val { font-size: 14px; font-weight: 700; font-variant-numeric: tabular-nums; }
.bt-val.up { color: var(--danger); }
.bt-val.down { color: var(--success); }
.chart-label { font-size: 12px; color: var(--text-3); }
.row-selected td { background: var(--accent-soft) !important; }
.card-kline { min-height: 380px; }
.card-indicator { min-height: 180px; }

@media (max-width: 1100px) {
  .main-grid { grid-template-columns: 1fr; height: auto; overflow-y: auto; padding: 12px 12px 20px; }
  .left-panel { overflow: visible; max-height: 46vh; }
  .right-panel { overflow: visible; }
  .card-full { height: 46vh; }
}
@media (max-width: 720px) {
  .page { padding: 12px; }
  .main-grid { padding: 10px; gap: 10px; }
  .left-panel { max-height: none; }
  .card-full { height: auto; max-height: 60vh; }
  .notif-stack { left: 12px; right: 12px; max-width: none; }
}
@media print { .no-print { display: none !important; } }
</style>
