<template>
  <NCard size="small" title="键盘快捷键">
    <div v-for="group in SHORTCUT_GROUPS" :key="group" class="shortcut-group">
      <div class="group-title">{{ group }}</div>
      <div v-for="s in byGroup(group)" :key="s.keys" class="shortcut-row">
        <kbd>{{ s.keys }}</kbd>
        <span class="label">{{ s.label }}</span>
        <span v-if="s.desc" class="desc">{{ s.desc }}</span>
      </div>
    </div>
    <p class="muted">
      输入框/文本域内不触发单键快捷键；⌘/Ctrl K 始终聚焦顶部诊股输入。按 <kbd>?</kbd>
      可随时打开帮助。
    </p>
  </NCard>
</template>

<script setup lang="ts">
import { NCard } from 'naive-ui'
import { SHORTCUTS, SHORTCUT_GROUPS, type ShortcutDef } from '../../constants/shortcuts'

function byGroup(group: ShortcutDef['group']) {
  return SHORTCUTS.filter(s => s.group === group)
}
</script>

<style scoped>
.shortcut-group { margin-bottom: 10px; }
.group-title { font-size: 11px; color: var(--text-3); margin-bottom: 4px; }
.shortcut-row { display: flex; align-items: baseline; gap: 10px; padding: 3px 0; border-bottom: 1px solid var(--border); }
.shortcut-row:last-child { border-bottom: none; }
kbd {
  min-width: 78px; display: inline-block; font-family: ui-monospace, monospace;
  font-size: 11px; color: var(--text); background: var(--surface-2);
  border: 1px solid var(--border); border-bottom-width: 2px; border-radius: 5px;
  padding: 1px 5px; text-align: center;
}
.label { font-size: 12px; color: var(--text); }
.desc { font-size: 11px; color: var(--text-3); margin-left: auto; }
.muted { color: var(--text-3); font-size: 12px; line-height: 1.6; margin: 6px 0 0; }
</style>
