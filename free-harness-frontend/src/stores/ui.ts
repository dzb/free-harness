import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import { darkTheme, lightTheme } from 'naive-ui'
import { ACCENTS, accentOverrides, type AccentId } from '../styles/theme'

export type ThemeMode = 'dark' | 'light' | 'system'

const ACCENT_IDS: AccentId[] = ['blue', 'teal', 'violet', 'amber']

export const useUiStore = defineStore('ui', () => {
  const savedTheme = localStorage.getItem('fh-theme') || 'dark'
  const themeMode = ref<ThemeMode>(
    savedTheme === 'light' || savedTheme === 'system' ? savedTheme : 'dark'
  )
  const savedAccent = localStorage.getItem('fh-accent') as AccentId | null
  const accent = ref<AccentId>(savedAccent && ACCENT_IDS.includes(savedAccent) ? savedAccent : 'blue')

  // 跟随系统：只监听媒体查询，不依赖服务端
  const media = typeof window !== 'undefined' && typeof window.matchMedia === 'function'
    ? window.matchMedia('(prefers-color-scheme: light)')
    : null
  const systemLight = ref(media?.matches ?? false)
  media?.addEventListener?.('change', (e) => { systemLight.value = e.matches })

  const isLight = computed(() =>
    themeMode.value === 'light' || (themeMode.value === 'system' && systemLight.value)
  )

  // 跨视图"问 Agent"上下文通道（frontend-agent-design §3 F3）：
  // 视图把当前状态摘要写入 draft，ChatView 挂载时预填输入框
  const chatDraft = ref('')
  function setChatDraft(d: string) { chatDraft.value = d }

  const savedStyle = localStorage.getItem('defaultInvestStyle')
  const defaultInvestStyle = ref(
    savedStyle && ['value', 'momentum', 'garp', 'quant'].includes(savedStyle) ? savedStyle : 'value'
  )
  const savedMode = localStorage.getItem('defaultDiagMode')
  const defaultDiagMode = ref(
    savedMode === 'full' || savedMode === 'light' ? savedMode : 'full'
  )

  const currentTheme = computed(() => (isLight.value ? lightTheme : darkTheme))
  const themeOverrides = computed(() => accentOverrides(isLight.value, accent.value))
  const accentCssVars = computed(() => {
    const a = ACCENTS[accent.value] || ACCENTS.blue
    return {
      '--accent': isLight.value ? a.light : a.dark,
      '--accent-soft': isLight.value ? a.lightSoft : a.darkSoft,
    } as Record<string, string>
  })

  function setThemeMode(mode: ThemeMode) {
    themeMode.value = mode
    localStorage.setItem('fh-theme', mode)
  }

  function setAccent(id: AccentId) {
    if (!ACCENT_IDS.includes(id)) return
    accent.value = id
    localStorage.setItem('fh-accent', id)
  }

  function toggleTheme() {
    // 快捷按钮只切明暗；想回到跟随系统在设置页选 system
    setThemeMode(isLight.value ? 'dark' : 'light')
  }

  return {
    chatDraft, setChatDraft,
    themeMode, setThemeMode,
    accent, setAccent, accentCssVars,
    isLight,
    currentTheme,
    themeOverrides,
    toggleTheme,
    defaultInvestStyle,
    defaultDiagMode,
  }
})
