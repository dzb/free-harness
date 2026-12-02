import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import { darkTheme, lightTheme } from 'naive-ui'
import { darkOverrides, lightOverrides } from '../styles/theme'

export const useUiStore = defineStore('ui', () => {
  const savedTheme = localStorage.getItem('fh-theme')
  const isLight = ref(savedTheme === 'light')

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
  const themeOverrides = computed(() => (isLight.value ? lightOverrides : darkOverrides))

  function toggleTheme() {
    isLight.value = !isLight.value
    localStorage.setItem('fh-theme', isLight.value ? 'light' : 'dark')
  }

  return {
    chatDraft, setChatDraft,
    isLight,
    currentTheme,
    themeOverrides,
    toggleTheme,
    defaultInvestStyle,
    defaultDiagMode,
  }
})
