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

  const defaultMarket = ref<'CN' | 'US' | 'HK'>(
    (localStorage.getItem('defaultMarket') as 'CN' | 'US' | 'HK') || 'CN'
  )
  const defaultInvestStyle = ref(
    localStorage.getItem('defaultInvestStyle') || 'value'
  )
  const defaultDiagMode = ref(
    localStorage.getItem('defaultDiagMode') || 'full'
  )

  const currentTheme = computed(() =>
    isLight.value ? Object.assign({}, lightTheme, warmLight) : darkTheme
  )

  function toggleTheme() {
    isLight.value = !isLight.value
  }

  return {
    isLight,
    currentTheme,
    toggleTheme,
    defaultMarket,
    defaultInvestStyle,
    defaultDiagMode,
  }
})
