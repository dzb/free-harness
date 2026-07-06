import { ref, computed } from 'vue'
import { useMarketStore } from '../stores/market'

export function useDiagnosis() {
  const store = useMarketStore()

  const diagCode = ref('')
  const diagMode = ref('full')
  const investStyle = ref('valueContrarian')
  const showDiag = ref(true)

  const diagModeOptions = [
    { label: '完整', value: 'full' },
    { label: '快速', value: 'fast' },
    { label: '深度', value: 'deep' }
  ]

  const investStyleOptions = [
    { label: '价值', value: 'valueContrarian' },
    { label: '成长', value: 'growth' },
    { label: '趋势', value: 'momentum' },
    { label: '平衡', value: 'balanced' }
  ]

  const diagPlaceholder = computed(() => {
    const placeholders: Record<string, string> = {
      CN: '输入代码 (如: 600519)',
      US: '输入代码 (如: AAPL)',
      HK: '输入代码 (如: 00700)'
    }
    return placeholders[store.activeMarket] || '输入代码'
  })

  const startDiagnosis = async (code?: string) => {
    const targetCode = code || diagCode.value
    if (!targetCode) return

    showDiag.value = true

    try {
      await store.diagnose(targetCode, diagMode.value, investStyle.value)
    } catch (error) {
      console.error('Diagnosis failed:', error)
    }
  }

  const cancelDiagnosis = async () => {
    await store.cancelDiagnosis()
  }

  const toggleDiagExpand = () => {
    showDiag.value = !showDiag.value
  }

  return {
    diagCode,
    diagMode,
    investStyle,
    showDiag,
    diagModeOptions,
    investStyleOptions,
    diagPlaceholder,
    startDiagnosis,
    cancelDiagnosis,
    toggleDiagExpand,

    // Store state
    diagLoading: computed(() => store.diagLoading),
    diagProgress: computed(() => store.diagProgress),
    diagLabel: computed(() => store.diagLabel),
    diagnosis: computed(() => store.diagnosis)
  }
}
