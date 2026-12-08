# 键盘快捷键

Web 端全局快捷键，输入框/文本域内不触发单键快捷键；`?` 随时打开帮助弹窗，
`/settings → 对话与界面 → 键盘快捷键` 也有同一份表。

## 键位

| 分组 | 键 | 动作 |
|---|---|---|
| 导航 | `g h` | 概览 `/` |
| 导航 | `g c` | 对话 `/chat` |
| 导航 | `g a` | Agent `/agent` |
| 导航 | `g b` | 回测 `/backtest` |
| 导航 | `g x` | 批量 `/batch` |
| 导航 | `g e` | 板块 `/sector` |
| 导航 | `g s` | 设置 `/settings` |
| 操作 | `t` | 切换暗/亮（不改变「跟随系统」以外的模式选择逻辑，等同头部快捷按钮） |
| 操作 | `?` | 打开/关闭快捷键帮助 |
| 操作 | `⌘/Ctrl K` | 聚焦顶部诊股代码输入框 |
| 操作 | `⌘/Ctrl Shift F` | 打开对话消息搜索（仅对话页） |
| 输入 | `Enter` | 对话发送 |
| 输入 | `Shift Enter` | 对话换行 |

## 行为约定

- **chord**：先按 `g`，1 秒内按第二个键；超时/按错自动取消；
- `?` = `Shift + /`，在输入框内不触发；
- `t` 只切明/暗，不把主题模式改成 `system`；跟随系统在设置页选；
- `⌘/Ctrl K` 无论焦点在哪都生效，并阻止浏览器默认地址栏搜索；
- `⌘/Ctrl Shift F` 派发 `fh-message-search`，由对话页打开搜索弹窗；其他页面忽略；
- `Esc` 关闭帮助弹窗并清理 chord；
- 单键快捷键在 `INPUT/TEXTAREA/SELECT/contenteditable` 内全部跳过；
- 带 `Ctrl/Meta/Alt` 的组合不进入单键逻辑（只有 `⌘/Ctrl K` 单独处理）。

## 实现

- `constants/shortcuts.ts`：唯一键位目录（帮助弹窗、设置页共用）；
- `components/layout/ShortcutHost.vue`：挂在 `App.vue`，监听 window keydown，
  处理 chord / 主题 / 帮助 / 聚焦事件；
- `AppHeader` 监听 `fh-focus-stock` 自定义事件，聚焦 NInput；
- `components/settings/SettingsShortcutsPanel.vue`：设置页只读快捷键表。

## 边界

- 快捷键是 Web 端行为；TUI 有自己的 `/help` 与命令，不走本层；
- 不覆盖浏览器保留键（如 `Ctrl+R`/`Ctrl+W`），只拦截 `⌘/Ctrl K`；
- 移动端没有物理键盘时不适用；帮助弹窗仍可从设置页打开；
- 帮助弹窗只列当前已实现键位，不做自定义/改键（留后续）。

## 测试

- `ShortcutHost.spec.ts`：`?` 打开帮助、`g c` 路由跳转、输入框忽略单键、
  `t` 切主题、`⌘K` 派发聚焦事件、`⌘Shift F` 派发消息搜索；
- `SettingsView.spec.ts` 覆盖设置页 Tab；前端 `vue-tsc` + `vite build` + artifact 检查。
