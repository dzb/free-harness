<template>
  <NModal v-model:show="helpOpen" preset="card" title="键盘快捷键" class="shortcut-modal"
    :auto-focus="false" style="max-width:560px">
    <div v-for="group in SHORTCUT_GROUPS" :key="group" class="shortcut-group">
      <div class="shortcut-group-title">{{ group }}</div>
      <div v-for="s in byGroup(group)" :key="s.keys" class="shortcut-row">
        <kbd>{{ s.keys }}</kbd>
        <span class="shortcut-label">{{ s.label }}</span>
        <span v-if="s.desc" class="shortcut-desc">{{ s.desc }}</span>
      </div>
    </div>
    <template #footer>
      <span class="shortcut-hint">按 ? 或 Esc 关闭 · 输入框内不触发单键快捷键</span>
    </template>
  </NModal>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { NModal } from 'naive-ui'
import { useUiStore } from '../../stores/ui'
import { SHORTCUTS, SHORTCUT_GROUPS, type ShortcutDef } from '../../constants/shortcuts'

const router = useRouter()
const ui = useUiStore()
const helpOpen = ref(false)
let chord = ''
let chordTimer: ReturnType<typeof setTimeout> | null = null

const ROUTES: Record<string, string> = {
  h: '/', c: '/chat', a: '/agent', b: '/backtest', x: '/batch', e: '/sector', s: '/settings',
}

function byGroup(group: ShortcutDef['group']) {
  return SHORTCUTS.filter(s => s.group === group)
}

function isEditable(target: EventTarget | null): boolean {
  const el = target as HTMLElement | null
  if (!el) return false
  const tag = el.tagName
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable
}

function clearChord() {
  chord = ''
  if (chordTimer) { clearTimeout(chordTimer); chordTimer = null }
}

function onKeydown(e: KeyboardEvent) {
  const key = e.key
  const lower = key.toLowerCase()

  if ((e.metaKey || e.ctrlKey) && e.shiftKey && !e.altKey && lower === 'f') {
    e.preventDefault()
    window.dispatchEvent(new CustomEvent('fh-message-search'))
    return
  }

  // ⌘/Ctrl+K：无论焦点在哪都聚焦诊股输入框（不触发浏览器搜索）
  if ((e.metaKey || e.ctrlKey) && !e.altKey && lower === 'k') {
    e.preventDefault()
    window.dispatchEvent(new CustomEvent('fh-focus-stock'))
    return
  }

  if (key === 'Escape') {
    if (helpOpen.value) {
      helpOpen.value = false
      e.preventDefault()
    }
    clearChord()
    return
  }

  if (isEditable(e.target)) return
  if (e.metaKey || e.ctrlKey || e.altKey) return

  if (key === '?') {
    e.preventDefault()
    helpOpen.value = !helpOpen.value
    clearChord()
    return
  }

  if (lower === 't') {
    e.preventDefault()
    ui.toggleTheme()
    clearChord()
    return
  }

  if (chord === 'g') {
    const path = ROUTES[lower]
    clearChord()
    if (path) {
      e.preventDefault()
      void router.push(path)
    }
    return
  }

  if (lower === 'g') {
    chord = 'g'
    if (chordTimer) clearTimeout(chordTimer)
    chordTimer = setTimeout(clearChord, 1000)
  }
}

onMounted(() => window.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  clearChord()
})
</script>

<style scoped>
.shortcut-group { margin-bottom: 14px; }
.shortcut-group-title { font-size: 11px; color: var(--text-3); margin-bottom: 6px; letter-spacing: .04em; }
.shortcut-row { display: flex; align-items: baseline; gap: 10px; padding: 4px 0; border-bottom: 1px solid var(--border); }
.shortcut-row:last-child { border-bottom: none; }
kbd {
  min-width: 82px; display: inline-block; font-family: ui-monospace, monospace;
  font-size: 11px; color: var(--text); background: var(--surface-2);
  border: 1px solid var(--border); border-bottom-width: 2px; border-radius: 5px;
  padding: 1px 6px; text-align: center;
}
.shortcut-label { font-size: 13px; color: var(--text); }
.shortcut-desc { font-size: 11px; color: var(--text-3); margin-left: auto; }
.shortcut-hint { font-size: 11px; color: var(--text-3); }
</style>
