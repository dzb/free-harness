/** 全局快捷键目录 — 帮助弹窗、设置页与文档共用同一份列表。 */
export interface ShortcutDef {
  group: '导航' | '操作' | '输入'
  keys: string
  label: string
  desc?: string
}

export const SHORTCUTS: ShortcutDef[] = [
  { group: '导航', keys: 'g h', label: '概览', desc: '首页' },
  { group: '导航', keys: 'g c', label: '对话', desc: '聊天页' },
  { group: '导航', keys: 'g a', label: 'Agent', desc: 'Agent 工作台' },
  { group: '导航', keys: 'g b', label: '回测', desc: '组合回测' },
  { group: '导航', keys: 'g x', label: '批量', desc: '批量分析' },
  { group: '导航', keys: 'g e', label: '板块', desc: '板块趋势' },
  { group: '导航', keys: 'g s', label: '设置', desc: '设置页' },
  { group: '操作', keys: 't', label: '切换明暗', desc: '暗色 / 亮色' },
  { group: '操作', keys: '?', label: '快捷键帮助', desc: '打开/关闭本弹窗' },
  { group: '操作', keys: '⌘/Ctrl K', label: '聚焦诊股输入', desc: '跳到顶部代码输入框' },
  { group: '操作', keys: '⌘/Ctrl Shift F', label: '搜索消息', desc: '跨会话搜索对话' },
  { group: '输入', keys: 'Enter', label: '发送消息', desc: '对话输入框内' },
  { group: '输入', keys: 'Shift Enter', label: '换行', desc: '对话输入框内' },
]

export const SHORTCUT_GROUPS: ShortcutDef['group'][] = ['导航', '操作', '输入']
