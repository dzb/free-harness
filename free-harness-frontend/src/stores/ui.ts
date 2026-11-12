import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import { darkTheme, lightTheme } from 'naive-ui'

const warmLight = {
  common: {
    primaryColor: '#D4850A',
    primaryColorHover: '#E8963E',
    primaryColorPressed: '#B8730A',
    primaryColorSuppl: '#F0C060',
    infoColor: '#D4A24E',
    successColor: '#7A9D54',
    warningColor: '#D4850A',
    errorColor: '#C0503C',
    bodyColor: '#FFF8F2',
    cardColor: '#FFFFFF',
    popoverColor: '#FFFFFF',
    inputColor: '#FFFBF7',
    modalColor: '#FFFFFF',
    tableColor: '#FFFDF9',
    textColor1: '#3D2B14',
    textColor2: '#5C4220',
    textColor3: '#8B7355',
    borderColor: '#333333',
    dividerColor: '#F0E0D0',
    closeColor: '#8B7355',
    closeColorHover: '#5C4220',
  },
}

export const useUiStore = defineStore('ui', () => {
  const isLight = ref(false)

  // 跨视图"问 Agent"上下文通道（frontend-agent-design §3 F3）：
  // 视图把当前状态摘要写入 draft，ChatView 挂载时预填输入框
  const chatDraft = ref('')
  function setChatDraft(d: string) { chatDraft.value = d }

  // localStorage 值做白名单校验 — 手改任意字符串不得穿透类型（审计 B3）
  const savedMarket = localStorage.getItem('defaultMarket')
  const defaultMarket = ref<'CN'>(
    // 多市场移除后 localStorage 里的 US/HK 一律回落 CN
    savedMarket === 'CN' ? savedMarket : 'CN'
  )
  const savedStyle = localStorage.getItem('defaultInvestStyle')
  const defaultInvestStyle = ref(
    savedStyle && ['value', 'momentum', 'garp', 'quant'].includes(savedStyle) ? savedStyle : 'value'
  )
  const savedMode = localStorage.getItem('defaultDiagMode')
  const defaultDiagMode = ref(
    savedMode === 'full' || savedMode === 'light' ? savedMode : 'full'
  )

  const currentTheme = computed(() =>
    isLight.value ? Object.assign({}, lightTheme, warmLight) : darkTheme
  )

  function toggleTheme() {
    isLight.value = !isLight.value
  }

  return {
    chatDraft, setChatDraft,
    isLight,
    currentTheme,
    toggleTheme,
    defaultMarket,
    defaultInvestStyle,
    defaultDiagMode,
  }
})
