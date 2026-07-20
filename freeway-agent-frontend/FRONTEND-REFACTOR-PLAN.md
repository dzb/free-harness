# Freeway Agent 前端架构重构方案

> 版本：v1.0 | 日期：2025-07-11 | 作者：悟空工程师

---

## 目录

1. [现状分析](#1-现状分析)
2. [路由设计](#2-路由设计)
3. [App.vue 拆分方案](#3-appvue-拆分方案)
4. [Store 拆分方案](#4-store-拆分方案)
5. [废弃组件与 Composable 清理](#5-废弃组件与-composable-清理)
6. [渐进式迁移步骤](#6-渐进式迁移步骤)
7. [风险评估与缓解](#7-风险评估与缓解)

---

## 1. 现状分析

### 1.1 当前架构概览

```
freeway-agent-frontend/src/
├── App.vue                ← 1134行单体：模板(352行) + 脚本(606行) + 样式(172行)
├── main.ts                ← 仅 createApp + createPinia
├── stores/
│   └── market.ts          ← 单一Store承载所有状态(291行)
├── components/            ← 9个组件，仅3个被引用
│   ├── KLineChart.vue     ← ✓ 已引用
│   ├── ChatView.vue       ← ✓ 已引用
│   ├── SectorPanel.vue    ← ✓ 已引用
│   ├── AppHeader.vue      ← ✗ 未引用（废弃）
│   ├── DiagnosisPanel.vue ← ✗ 未引用（废弃）
│   ├── DiagnosisProgress.vue ← ✗ 未引用（废弃）
│   ├── HealthIndicator.vue   ← ✗ 未引用（废弃）
│   ├── NotificationStack.vue ← ✗ 未引用（废弃）
│   └── QuoteTable.vue        ← ✗ 未引用（废弃）
└── composables/           ← 4个文件，全部未被 App.vue 引用
    ├── useDiagnosis.ts
    ├── useHealth.ts
    ├── useNotifications.ts
    └── useQuotes.ts
```

### 1.2 核心问题

| 问题 | 严重程度 | 说明 |
|------|----------|------|
| 无路由系统 | 高 | `chatMode` 布尔值 + 多个 `v-if` 控制视图切换，无法深链、无法浏览器前进后退 |
| App.vue 巨型单体 | 高 | 1134 行混合模板/逻辑/样式，难以维护和测试 |
| 单一 Store | 高 | `market.ts` 承载行情、诊股、通知 3 类完全不相关的状态 |
| 废弃代码堆积 | 中 | 6 个组件 + 4 个 composable 未被引用，增加认知负担 |
| URL 无状态 | 中 | 诊股结果无法通过 URL 分享，刷新即丢失上下文 |
| 样式全局污染 | 低 | 所有样式写在 App.vue 非 scoped 块中 |

---

## 2. 路由设计

### 2.1 路由表

| 路径 | 视图组件 | 描述 |
|------|----------|------|
| `/` | `HomeView` | 行情首页：左面板自选列表 + 右面板 K线/指标/选股/反思 |
| `/diagnosis/:code` | `DiagnosisView` | 诊股页：接收股票代码，触发 SSE 流式诊断 |
| `/chat` | `ChatView` | AI 对话页面 |
| `/backtest` | `BacktestView` | 策略回测页面 |
| `/batch` | `BatchView` | 批量评分页面 |
| `/sector` | `SectorView` | 板块分析页面 |
| `/settings` | `SettingsView` | 设置页面（主题、默认市场、投资风格偏好） |

### 2.2 安装依赖

```bash
cd freeway-agent-frontend
npm install vue-router@4
```

### 2.3 `router/index.ts` 完整代码

```typescript
// src/router/index.ts
import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    name: 'home',
    component: () => import('@/views/HomeView.vue'),
    meta: { title: '行情', keepAlive: true },
  },
  {
    path: '/diagnosis/:code',
    name: 'diagnosis',
    component: () => import('@/views/DiagnosisView.vue'),
    meta: { title: 'AI 诊股' },
    props: true, // 将 :code 作为 props.code 传入
  },
  {
    path: '/chat',
    name: 'chat',
    component: () => import('@/views/ChatView.vue'),
    meta: { title: 'AI 对话' },
  },
  {
    path: '/backtest',
    name: 'backtest',
    component: () => import('@/views/BacktestView.vue'),
    meta: { title: '策略回测' },
  },
  {
    path: '/batch',
    name: 'batch',
    component: () => import('@/views/BatchView.vue'),
    meta: { title: '批量评分' },
  },
  {
    path: '/sector',
    name: 'sector',
    component: () => import('@/views/SectorView.vue'),
    meta: { title: '板块分析' },
  },
  {
    path: '/settings',
    name: 'settings',
    component: () => import('@/views/SettingsView.vue'),
    meta: { title: '设置' },
  },
  {
    // 兜底：未匹配路由重定向到首页
    path: '/:pathMatch(.*)*',
    redirect: '/',
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
  scrollBehavior() {
    return { top: 0 }
  },
})

// 全局守卫：动态 title
router.afterEach((to) => {
  const title = to.meta.title as string | undefined
  document.title = title ? `${title} - Freeway Agent` : 'Freeway Agent'
})

export default router
```

### 2.4 `main.ts` 修改

```typescript
// src/main.ts
import { createApp } from 'vue'
import { createPinia } from 'pinia'
import router from './router'
import App from './App.vue'

const app = createApp(App)
app.use(createPinia())
app.use(router)
app.mount('#app')
```

### 2.5 路由导航入口（Header 按钮改造）

当前 Header 中的视图切换按钮（对话、批量评分、回测）将由 `v-if` + `chatMode`/`showBacktest` 改为 `<router-link>` 或编程式导航：

```typescript
// 替换: chatMode = !chatMode
// 改为: router.push('/chat')
// 替换: showBacktest = !showBacktest
// 改为: router.push('/backtest')
```

---

## 3. App.vue 拆分方案

### 3.1 拆分后的 App.vue（精简版 ~60 行）

`App.vue` 仅保留全局 Shell：主题配置、消息提供者、Header、RouterView。

```vue
<template>
  <NConfigProvider :theme="currentTheme">
    <NMessageProvider>
      <NLayout class="app" :class="{ 'light-mode': uiStore.isLight }">
        <NLayoutHeader bordered>
          <AppHeader />
        </NLayoutHeader>
        <NLayoutContent>
          <RouterView v-slot="{ Component }">
            <KeepAlive :include="['HomeView']">
              <component :is="Component" />
            </KeepAlive>
          </RouterView>
        </NLayoutContent>
      </NLayout>
    </NMessageProvider>
  </NConfigProvider>
</template>

<script setup lang="ts">
import { NConfigProvider, NLayout, NLayoutHeader, NLayoutContent, NMessageProvider } from 'naive-ui'
import { RouterView } from 'vue-router'
import AppHeader from '@/components/layout/AppHeader.vue'
import { useUiStore } from '@/stores/ui'

const uiStore = useUiStore()
const currentTheme = computed(() =>
  uiStore.isLight
    ? Object.assign({}, lightTheme, warmLight)
    : darkTheme
)
</script>
```

### 3.2 各视图逻辑映射

#### 3.2.1 AppHeader（新增共享布局组件）

将 Header 部分（App.vue 第 6–57 行）提取为独立组件 `components/layout/AppHeader.vue`：

| 来源 (App.vue 行号) | 内容 |
|---|---|
| 8–21 | Logo、市场切换 NTabs、健康指示点 |
| 22–55 | 诊股输入框、模式/风格选择、操作按钮行、通知堆栈 |
| 903–921 | `healthTopics`、`fetchHealth()` |
| 923 | `onMounted` 初始化逻辑 |

改造要点：诊股按钮从直接调用 `store.runDiagnosis()` 改为 `router.push('/diagnosis/' + diagCode)`。

#### 3.2.2 HomeView（行情首页）

路径：`/`，对应 App.vue 中**非 Chat、非 Diagnosis 的默认状态**。

| 来源 (App.vue) | 内容 |
|---|---|
| 62–87（左面板） | 行情表格（NDataTable + 搜索自选 + 自选管理） |
| 205–212 | K 线图卡片 |
| 215–228（CN） / 237–251（US/HK） | 技术指标卡片 |
| 230–235 | A 股选股信号 |
| 253–256 | 诊股历史 |
| 258–282 | 反思历史面板 |
| 339–343 | 空状态提示 |
| 394–450 | 批量评分全部逻辑 |
| 452–490 | 回测全部逻辑 |
| 492–518 | 自选搜索逻辑 |
| 597–700 | 行情列定义 + 行点击 + selectStock |
| 797–856 | 图表叠加 + 指标获取 |
| 863–888 | 记忆/反思逻辑 |
| 891–900 | 诊股历史列定义 |

#### 3.2.3 DiagnosisView（诊股页）

路径：`/diagnosis/:code`，对应 App.vue 诊股相关区块。

| 来源 (App.vue) | 内容 |
|---|---|
| 98–144 | 进度时间线（stageGroups） |
| 146–156 | 错误状态卡片 |
| 158–201 | 完整诊股报告（决策框 + 推理 + NCollapse） |
| 520–588 | `stageGroups` computed（STAGE_ORDER + 分组逻辑） |
| 701–734 | `selectStock` + `runDiagnosis` |
| 736–769 | `decisionLabel`、`downloadMd`、`roleLabel` |

**SSE 关键设计**：组件 `onMounted` 时从 `props.code` 或 `route.params.code` 启动诊股。组件 `onUnmounted` 时调用 `diagnosisStore.cancelDiagnosis()` 清理 SSE 连接。

#### 3.2.4 ChatView（对话页）

路径：`/chat`，对应现有 `components/ChatView.vue`。

直接使用现有组件，无需从 App.vue 提取额外逻辑。需确认 ChatView.vue 支持独立渲染（不依赖 App.vue 的局部状态）。

#### 3.2.5 BacktestView（回测页）

路径：`/backtest`，对应 App.vue 回测卡片。

| 来源 (App.vue) | 内容 |
|---|---|
| 310–334 | 回测卡片模板 |
| 452–490 | 回测逻辑（`btStrategy`、`btLoading`、`btResult`、`runBacktest`、`fmtPct`） |
| 461–471 | 回测期列表列定义 |

#### 3.2.6 BatchView（批量评分页）

路径：`/batch`，对应 App.vue 批量评分卡片。

| 来源 (App.vue) | 内容 |
|---|---|
| 284–308 | 批量评分结果卡片模板 |
| 394–450 | 批量评分逻辑（`batchLoading`、`batchResult`、`runBatch`、`batchDisplay`） |
| 402–415 | 批量评序列定义 |

#### 3.2.7 SectorView（板块页）

路径：`/sector`，包裹现有 `components/SectorPanel.vue`。

需评估 SectorPanel.vue 是否可独立渲染——检查其是否依赖 App.vue 的 `store.activeMarket` 等全局状态。

#### 3.2.8 SettingsView（设置页）

路径：`/settings`，**全新创建**。

包含：
- 主题切换（亮色/暗色）
- 默认市场选择
- 默认投资风格选择
- 每项设置写入 `uiStore` 并持久化到 `localStorage`

### 3.3 文件结构变更汇总

```
src/
├── App.vue                      ← 精简为 ~60 行 Shell
├── main.ts                      ← +router 注册
├── router/
│   └── index.ts                 ← 新增
├── views/                       ← 新增目录
│   ├── HomeView.vue             ← 从 App.vue 提取（~350 行）
│   ├── DiagnosisView.vue        ← 从 App.vue 提取（~200 行）
│   ├── ChatView.vue             ← 复用现有组件
│   ├── BacktestView.vue         ← 从 App.vue 提取（~120 行）
│   ├── BatchView.vue            ← 从 App.vue 提取（~100 行）
│   ├── SectorView.vue           ← 包裹 SectorPanel
│   └── SettingsView.vue         ← 全新
├── components/
│   ├── layout/
│   │   └── AppHeader.vue        ← 从 App.vue 提取（~100 行）
│   ├── KLineChart.vue           ← 保留
│   ├── ChatView.vue             ← 保留（可能移到 views/）
│   └── SectorPanel.vue          ← 保留
└── stores/
    ├── market.ts                ← 拆分后保留行情部分
    ├── diagnosis.ts             ← 新增
    ├── notification.ts          ← 新增
    └── ui.ts                    ← 新增
```

---

## 4. Store 拆分方案

### 4.1 现状：`market.ts` 状态全集 (291 行)

```
market.ts
├── 行情域 (quotes, kline, signals, loading, activeMarket)
├── 自选域 (watchlistCache, searchResults)
├── 诊股域 (diagnosis, diagLoading, diagProgress, diagLabel, diagStages, diagHistory)
├── 通知域 (notifications, eventSource, connectEvents)
├── 采集域 (collectData)
└── 方法全集 (fetchQuotes, fetchKLine, runScreener, runDiagnosis, switchMarket, ...)
```

### 4.2 拆分后各 Store 职责

#### `stores/market.ts` — 行情 Store

**职责**：行情快照、K 线数据、自选管理、选股信号、市场切换。

```typescript
// 状态
quotes: Ref<any[]>           // 当前市场行情快照
kline: Ref<any[]>            // 选中股票的K线数据
signals: Ref<any[]>          // 选股信号列表
loading: Ref<boolean>        // 行情加载状态
activeMarket: Ref<Market>    // 当前市场 (CN/US/HK)
searchResults: Ref<StockIdentity[]> // 搜索结果
watchlistCache: Ref<Record<string, string[]>>

// 方法
fetchQuotes(market?)         // 拉取行情
fetchKLine(code, market?)    // 拉取K线
runScreener()                // 运行选股器
switchMarket(market)         // 切换市场（清空旧数据 + 拉新行情）
addToWatchlist(market, code) // 添加自选
removeFromWatchlist(market, code) // 移除自选
loadWatchlist(market)        // 加载自选列表
searchStocks(query)          // 搜索股票
```

**边界**：不感知诊股、通知、UI 主题。`activeMarket` 保留在此因为它是行情数据的核心维度。

#### `stores/diagnosis.ts` — 诊股 Store

**职责**：SSE 流式诊股全生命周期管理。

```typescript
// 状态
diagnosis: Ref<any>          // 诊股结果对象 {ticker, decision, confidence, ...}
diagLoading: Ref<boolean>    // 是否正在诊股
diagProgress: Ref<number>    // 进度百分比 (0-100)
diagLabel: Ref<string>       // 当前步骤标签
diagStages: Ref<Stage[]>     // SSE 阶段列表
diagHistory: Ref<any[]>      // 诊股历史记录

// 方法
runDiagnosis(code, market?, mode?, investStyle?)  // 启动SSE诊股
cancelDiagnosis()            // 取消诊股
abortDiagnosis()             // 强制关闭SSE（内部用）
fetchDiagHistory(code)       // 拉取诊股历史
mapResult(evt)               // SSE事件→结果对象（内部用）
```

**边界**：不依赖 `marketStore.quotes`，仅在 `runDiagnosis` 时需要 `activeMarket` 来确定 API endpoint。通过参数传入 market 实现解耦。

#### `stores/notification.ts` — 通知 Store

**职责**：SSE 事件总线通知的接收与缓存。

```typescript
// 状态
notifications: Ref<Notification[]>  // 最近N条通知

// 方法
connectEvents()              // 建立 /api/events/stream SSE 连接
disconnectEvents()           // 关闭连接（供 cleanup）
```

**边界**：完全独立，不依赖其他 Store。在 App.vue `onMounted` 中调用 `connectEvents()`。

#### `stores/ui.ts` — UI Store

**职责**：全局 UI 状态（主题、偏好设置）。

```typescript
// 状态
isLight: Ref<boolean>             // 亮色/暗色模式
defaultMarket: Ref<Market>        // 默认市场 (localStorage 持久化)
defaultInvestStyle: Ref<string>   // 默认投资风格
defaultDiagMode: Ref<string>      // 默认诊股模式 (full/light)

// 方法
toggleTheme()                     // 切换主题
setDefaultMarket(market)          // 设置默认市场
setDefaultInvestStyle(style)      // 设置默认投资风格
```

**边界**：纯前端状态，不发起网络请求。通过 `localStorage` 持久化用户偏好。

### 4.3 Store 间依赖关系

```
                    ┌──────────┐
                    │  ui.ts   │ (独立)
                    └──────────┘

  ┌──────────┐     ┌──────────┐     ┌──────────────┐
  │market.ts │     │diagnosis │     │notification  │
  │          │     │  .ts     │     │    .ts       │
  │ activeMarket ──→ (参数传入)│     │  (独立)      │
  │          │     │          │     │              │
  └──────────┘     └──────────┘     └──────────────┘
```

- `diagnosis.ts` 不直接引用 `market.ts`，`activeMarket` 由调用方（View）从 `marketStore` 读取后作为参数传入。
- `notification.ts` 完全独立。
- `ui.ts` 完全独立。

---

## 5. 废弃组件与 Composable 清理

### 5.1 未引用组件分析

| 组件 | 行数 | 分析 | 处置 |
|------|------|------|------|
| `AppHeader.vue` | ~80 | 与 App.vue 第 6-57 行 Header 完全重复，且内联版已做增强（健康指示点增加 `warn` 状态） | **删除**。Phase 3 重新提取 `components/layout/AppHeader.vue` |
| `DiagnosisPanel.vue` | ~110 | 使用旧数据 schema（`{code, name, decision, summary}`），与 App.vue 新版 schema（含 `confidence`, `position`, `investmentPlan` 等）不兼容 | **删除**。已被 App.vue 第 158-201 行取代 |
| `DiagnosisProgress.vue` | ~90 | 使用扁平 `Phase[]` 数组，App.vue 已改用 DAG 分组的 `stageGroups` 计算属性（第 534-588 行） | **删除**。新版更复杂且不可降级 |
| `HealthIndicator.vue` | ~40 | 与 App.vue 第 16-20 行重复，内联版增加了 `warn` 状态（amber 色点） | **删除**。Phase 3 提取 Header 时一并重写 |
| `NotificationStack.vue` | ~35 | 与 App.vue 第 49-54 行重复。CSS 定位差异（组件用 `top:60px`，内联用 `bottom:12px`） | **删除**。内联版定位更合理 |
| `QuoteTable.vue` | ~70 | 与 App.vue 第 83-85 行重复。内联版有动态市场列定义（CN/US/HK 三套列），组件版只有通用列 | **删除**。内联版功能更完整 |

**结论**：6 个组件全部是废弃代码，直接删除。Phase 3 重新提取 Header 时从 App.vue 的实时代码中提取，而非复用旧组件。

### 5.2 未引用 Composable 分析

| Composable | 行数 | 分析 | 处置 |
|------------|------|------|------|
| `useDiagnosis.ts` | 73 | 封装了诊断输入状态和操作，但调用的 `store.diagnose()` 方法不存在（实际方法名是 `runDiagnosis`）。与 store 存在脱节 | **删除**。Phase 2 在 DiagnosisView 中重新实现 |
| `useHealth.ts` | 34 | 调用 `/api/health`（不存在的端点，实际是 `/api/datafeed`）。定时轮询逻辑可用但需修正 | **删除**。Phase 2 在 AppHeader 中用正确 API 重新实现 |
| `useNotifications.ts` | 70 | SSE 通知逻辑完整，`onUnmounted` 清理连接是好的实践 | **保留并修正**。其逻辑应迁移到 `stores/notification.ts`，composable 文件本身删除。核心逻辑（SSE 连接 + 自动重连 + 组件卸载清理）有价值 |
| `useQuotes.ts` | 34 | 简单封装了 `store.fetchQuotes()` 和 `collect`，无额外价值 | **删除**。逻辑直接在 HomeView 中实现 |

**结论**：`useNotifications.ts` 的 SSE 连接逻辑有价值，应在重构 `stores/notification.ts` 时参考。其余 3 个文件删除。

---

## 6. 渐进式迁移步骤

### Phase 1：基础设施铺设（零功能破坏）

**目标**：安装 vue-router，创建目录结构和路由配置，不影响现有功能。

| 步骤 | 操作 | 验证标准 |
|------|------|----------|
| 1.1 | `npm install vue-router@4` | `package.json` 出现 vue-router |
| 1.2 | 创建 `src/router/index.ts`（见 2.3 节完整代码） | TypeScript 编译通过 |
| 1.3 | 创建 `src/views/` 目录及 7 个占位 View 文件（每个只含 `<template><div>WIP</div></template>`） | 无编译错误 |
| 1.4 | 修改 `main.ts` 注册 router | 应用启动无报错 |
| 1.5 | 修改 `App.vue` 模板：将 `<NLayoutContent>` 内部替换为 `<RouterView />`，原有内容**注释保留**（或 `v-if="false"` 包裹） | 应用启动，首页显示 "WIP"，Header 仍正常工作 |
| 1.6 | **并行验证**：在 App.vue 中同时保留旧模板（`v-if="!routerReady"`）和新 RouterView（`v-if="routerReady"`），通过 URL hash 切换 | 两种模式均可运行 |

**Phase 1 完成后**：项目具备路由基础设施，旧代码仍可运行。`git tag v1.0-phase1`。

### Phase 2：逐视图迁移

**原则**：每次只迁移一个 View，迁移后立即验证，通过后再进行下一个。

| 步骤 | 操作 | 验证标准 |
|------|------|----------|
| 2.1 | 从 App.vue 提取 `AppHeader` 到 `components/layout/AppHeader.vue`，App.vue 改为引用组件 | Header 外观功能与原来完全一致 |
| 2.2 | 实现 `HomeView.vue`：迁移左面板（行情表格）+ 右面板默认内容（K 线、指标、选股、历史、反思）。从 App.vue 剪切对应代码块 | 首页 `/` 显示完整行情功能，点击股票可查看 K 线 |
| 2.3 | 实现 `DiagnosisView.vue`：迁移诊股进度 + 完整报告。实现 `onMounted` 从 route.params 启动诊股，`onUnmounted` 清理 SSE | `/diagnosis/600519` 触发诊股，SSE 进度条正常，报告渲染正确 |
| 2.4 | 实现 `ChatView.vue`：确认现有组件可独立渲染，必要时包裹一层 View | `/chat` 显示对话界面 |
| 2.5 | 实现 `BacktestView.vue`：迁移回测卡片逻辑 | `/backtest` 可执行回测并查看结果 |
| 2.6 | 实现 `BatchView.vue`：迁移批量评分逻辑 | `/batch` 可触发批量评分并查看结果 |
| 2.7 | 实现 `SectorView.vue`：包裹 `SectorPanel` | `/sector` 显示板块分析 |
| 2.8 | 实现 `SettingsView.vue`：全新构建设置页面 | `/settings` 可切换主题、设置偏好 |
| 2.9 | 移除 App.vue 中的旧代码块和 `v-if` 兼容逻辑 | App.vue 精简为 Shell 版本 |

**Phase 2 完成后**：所有视图通过路由独立访问。`git tag v1.0-phase2`。

### Phase 3：Store 拆分 + 清理

**原则**：拆分 Store 不改变任何组件的行为，仅重新组织状态归属。

| 步骤 | 操作 | 验证标准 |
|------|------|----------|
| 3.1 | 创建 `stores/diagnosis.ts`，从 `market.ts` 迁移诊断相关状态和方法 | 诊股功能不受影响 |
| 3.2 | 更新 `DiagnosisView.vue` 的 import（从 `useMarketStore` 改为 `useDiagnosisStore`） | 诊股页功能正常 |
| 3.3 | 创建 `stores/notification.ts`，参考 `useNotifications.ts` 的 SSE 逻辑 | 通知堆栈正常显示 |
| 3.4 | 更新 `AppHeader.vue` 的 import，通知从 `useNotificationStore` 获取 | 通知功能正常 |
| 3.5 | 创建 `stores/ui.ts`，从 App.vue 迁移 `isLight` 和主题配置 | 主题切换正常 |
| 3.6 | 更新所有引用 `isLight` 的组件 | 全局无编译错误 |
| 3.7 | 删除 6 个废弃组件 + 4 个废弃 composable | TypeScript 编译通过，无引用报错 |
| 3.8 | 全量回归测试 | 7 个页面功能完好 |

**Phase 3 完成后**：架构重构完毕。`git tag v1.0-phase3`。

---

## 7. 风险评估与缓解

### 7.1 SSE 连接与路由切换

**风险**：诊股使用 `EventSource` 长连接（`/api/analysis/{code}/stream`）。如果用户从 `/diagnosis/600519` 导航到 `/chat`，SSE 连接可能泄漏。

**缓解措施**：

1. **组件级生命周期管理**：`DiagnosisView.vue` 的 `onUnmounted` 中调用 `diagnosisStore.cancelDiagnosis()`，确保组件销毁时关闭 SSE。
2. **路由守卫兜底**：在 `router.beforeEach` 中检查 `diagnosisStore.diagLoading`，如果为 true 则先取消再导航：

```typescript
// router/index.ts
import { useDiagnosisStore } from '@/stores/diagnosis'

router.beforeEach((to, from) => {
  // 离开诊股页时自动取消进行中的诊断
  if (from.name === 'diagnosis') {
    const diagStore = useDiagnosisStore()
    if (diagStore.diagLoading) {
      diagStore.cancelDiagnosis()
    }
  }
})
```

3. **Store 级幂等保护**：`runDiagnosis()` 方法已有 `if (diagLoading.value) return` 防护，避免重复连接。`abortDiagnosis()` 在创建新连接前先关闭旧连接。

### 7.2 URL 参数与诊股流程兼容

**风险**：当前诊股参数（`diagMode`、`investStyle`）存储在组件局部 ref 中，切换到路由后如何传递？

**缓解措施**：

- 将 `diagMode` 和 `investStyle` 作为可选 query 参数：
  - `/diagnosis/600519?mode=light&style=momentum`
- `DiagnosisView.vue` 从 `route.query` 读取，未提供时从 `uiStore` 取默认值。
- 导航触发诊股时，Header 中的输入框使用 `router.push({ name: 'diagnosis', params: { code }, query: { mode, style } })`。

### 7.3 迁移期间功能保障

**风险**：Phase 2 逐步迁移期间，可能遗漏某个交互路径（如从 K 线图点击某按钮跳转到诊股）。

**缓解措施**：

1. **Phase 1 并行运行**：在 App.vue 中用 `v-if="useRouter"` 包裹 `<RouterView />`，旧模板用 `v-else`。通过 URL hash `#old` 回退到旧版。开发期间两个版本共存。
2. **功能清单对照**：逐个核对以下用户路径，确保迁移后完全覆盖：
   - [ ] 切换市场 (CN/US/HK) → 行情表刷新
   - [ ] 搜索添加自选 → 行情表增加行
   - [ ] 点击行情表行 → K 线图刷新
   - [ ] 输入代码点击诊股 → SSE 进度 + 报告
   - [ ] 诊股中切换市场 → 禁用
   - [ ] 诊股中取消 → SSE 关闭 + UI 恢复
   - [ ] 选择指标按钮 → 指标表显示
   - [ ] 点击批量评分 → 结果显示
   - [ ] 点击回测 → 回测结果显示
   - [ ] 点击对话 → 对话界面
   - [ ] 主题切换 → 亮色/暗色
   - [ ] 下载报告 → Markdown 文件下载
   - [ ] 反思按钮 → 反思结果显示
   - [ ] 通知显示 → 右下角通知堆栈
3. **每次迁移后立即验证**：针对该 View 覆盖的用户路径，手动走通一遍。

### 7.4 样式迁移风险

**风险**：App.vue 当前使用全局（非 scoped）`<style>` 块，样式会影响所有子组件。拆分到各 View 后，某些样式可能丢失或冲突。

**缓解措施**：

1. 全局基础样式（`html, body`, `.app`, `.main-grid`, 颜色变量）保留在 `App.vue` 或移至 `src/styles/global.css`。
2. 各 View 使用 `<style scoped>` 限制作用域。
3. 共享样式（如 `.dbox.BUY`, `.phase-node`, `.reflection-*`）提取到 `src/styles/diagnosis.css` 等模块化样式文件。
4. Naive UI 的 `:deep()` 穿透选择器（如 `.row-selected td`）保留在需要覆盖组件内部样式的 View 中。

### 7.5 回滚策略

- 每个 Phase 打 git tag，出问题时回滚到上一 tag。
- Phase 1 的并行运行机制确保随时可切回旧版。
- Store 拆分时保留 `market.ts` 的旧导出（re-export 新 Store 的方法），使组件无需立即修改 import 路径。

---

## 附录 A：文件变更清单

| 操作 | 文件 |
|------|------|
| 修改 | `src/main.ts` |
| 重写 | `src/App.vue`（1134 → ~60 行） |
| 新增 | `src/router/index.ts` |
| 新增 | `src/views/HomeView.vue` |
| 新增 | `src/views/DiagnosisView.vue` |
| 新增 | `src/views/ChatView.vue` |
| 新增 | `src/views/BacktestView.vue` |
| 新增 | `src/views/BatchView.vue` |
| 新增 | `src/views/SectorView.vue` |
| 新增 | `src/views/SettingsView.vue` |
| 新增 | `src/components/layout/AppHeader.vue` |
| 新增 | `src/stores/diagnosis.ts` |
| 新增 | `src/stores/notification.ts` |
| 新增 | `src/stores/ui.ts` |
| 修改 | `src/stores/market.ts`（移除诊股/通知相关代码） |
| 新增 | `src/styles/global.css`（可选，提取全局样式） |
| 删除 | `src/components/AppHeader.vue` |
| 删除 | `src/components/DiagnosisPanel.vue` |
| 删除 | `src/components/DiagnosisProgress.vue` |
| 删除 | `src/components/HealthIndicator.vue` |
| 删除 | `src/components/NotificationStack.vue` |
| 删除 | `src/components/QuoteTable.vue` |
| 删除 | `src/composables/useDiagnosis.ts` |
| 删除 | `src/composables/useHealth.ts` |
| 删除 | `src/composables/useNotifications.ts` |
| 删除 | `src/composables/useQuotes.ts` |
| 修改 | `package.json`（新增 vue-router 依赖） |

## 附录 B：预计工时

| Phase | 内容 | 预估工时 |
|-------|------|----------|
| Phase 1 | 路由基础设施 | 2h |
| Phase 2 | 逐视图迁移（7 个 View + 1 个 Header） | 8h |
| Phase 3 | Store 拆分 + 清理 | 3h |
| 总计 | | **13h** |
