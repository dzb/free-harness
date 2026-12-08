# 主题切换

Web 端支持 **暗色 / 亮色 / 跟随系统** 三种模式，以及 **蓝 / 青 / 紫 / 琥珀** 四套强调色。
入口：`/settings → 对话与界面 → 外观`；头部保留快捷明暗切换按钮。

## 模式

| 模式 | 行为 |
|---|---|
| `dark` | 默认深色 |
| `light` | 日间浅色 |
| `system` | 监听 `prefers-color-scheme: light`，随系统切换 |

- 选择写入 `localStorage.fh-theme`（`dark|light|system`）；
- `system` 模式下系统外观变化会实时更新；
- 头部快捷按钮只切明暗（`dark`/`light`），不会回到 `system`；想跟随系统在设置页选。

## 强调色

| id | 标签 | 暗色 | 亮色 |
|---|---|---|---|
| `blue` | 蓝（默认） | `#5b8cff` | `#2f6bff` |
| `teal` | 青 | `#2dd4bf` | `#0d9488` |
| `violet` | 紫 | `#a78bfa` | `#7c3aed` |
| `amber` | 琥珀 | `#f0b45a` | `#b45309` |

- 写入 `localStorage.fh-accent`；
- 同时驱动 Naive UI 的 `primaryColor/infoColor` 与 CSS 变量 `--accent`/`--accent-soft`；
- 涨跌色仍固定为 A 股红涨绿跌，不随强调色变化。

## 实现

- `stores/ui.ts`：`themeMode`、`isLight`（含 system 媒体查询）、`accent`、
  `currentTheme`（naive dark/light）、`themeOverrides`（`styles/theme.ts` 的
  `accentOverrides`）、`accentCssVars`；
- `App.vue`：`NConfigProvider` 使用 store 主题；`.app` 绑定强调色 CSS 变量；
  `watchEffect` 同步 `html.light-mode`、`color-scheme` 与首屏背景；
- `SettingsAppearancePanel.vue`：模式卡片 / 色点 / 实时预览（标签、按钮、卡片）；
- 图表：`KLineChart` 与 `BacktestNavChart` 使用 store 的明暗色（背景/网格/文字/
  基准线），切主题即时 `applyOptions`，不重建图表；
- `BacktestView` 指标卡改用 `--surface-2/--text-3/--warning` 等语义变量，去掉硬编码暗色。

## 边界

- 主题是**本浏览器偏好**，不写服务端；换浏览器/清 localStorage 会回默认暗色+蓝。
- TUI 主题是独立设置（`/api/settings/tui` 的 `theme`），与 Web 主题不联动。
- 图表涨跌色固定红/绿，不随强调色变化（行情语义不可改）。
- 切换即时生效，无刷新；`system` 模式依赖浏览器对 `prefers-color-scheme` 的支持。
- 暗/亮两套语义色需保持 WCAG 可读性；新增强调色时同时提供暗/亮两档（见 `ACCENTS`）。

## 测试

- `stores/ui.spec.ts`：默认暗色、明暗持久化、强调色 CSS 变量、system 媒体变化、
  快捷开关不回 system；
- `SettingsView.spec.ts`：对话与界面 Tab 渲染外观、切亮色写 `fh-theme`；
- `vue-tsc` + `vite build` + artifact 一致性检查。
