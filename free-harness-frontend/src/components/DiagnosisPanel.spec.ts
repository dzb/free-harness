import { beforeEach, describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Pinia } from 'pinia'
import DiagnosisPanel from './DiagnosisPanel.vue'
import { useDiagnosisStore } from '../stores/diagnosis'

function baseView(overrides: Record<string, unknown> = {}) {
  return {
    ticker: '600519',
    tickerName: '贵州茅台',
    date: '2026-11-19',
    decision: 'BUY',
    confidence: 72,
    position: 15,
    reasoning: '基本面稳健，估值合理',
    analystReports: [],
    debateSummary: '',
    investmentPlan: '',
    tradingPlan: '',
    riskDebateSummary: '',
    industry: '白酒',
    board: '主板',
    area: '',
    conceptTags: '',
    keyFactor: '毛利率回升',
    dissentRuling: '采纳多方',
    invalidation: '',
    confidenceBasis: '历史胜率 65%',
    failedNodes: [],
    degraded: false,
    fromHistory: true,
    orchestration: 'dag',
    ...overrides,
  }
}

describe('DiagnosisPanel', () => {
  let pinia: Pinia

  beforeEach(() => {
    pinia = createPinia()
    setActivePinia(pinia)
  })

  const mountPanel = () => mount(DiagnosisPanel, { global: { plugins: [pinia] } })

  it('渲染决策 / 置信度 / 仓位与可审计细节', () => {
    const store = useDiagnosisStore()
    store.diagnosis = baseView()

    const text = mountPanel().text()
    expect(text).toContain('贵州茅台(600519) 诊股报告')
    expect(text).toContain('买入')
    expect(text).toContain('置信度 72%')
    expect(text).toContain('仓位 15%')
    expect(text).toContain('毛利率回升')
    expect(text).toContain('采纳多方')
    expect(text).toContain('历史胜率 65%')
    // 未给出失效条件 → 可证伪性告警
    expect(text).toContain('未给出 — 该判断不可证伪')
  })

  it('错误态渲染失败原因与帮助文案', () => {
    const store = useDiagnosisStore()
    store.diagnosis = { error: '诊断节点失败', help: '技术面分析: 超时' }

    const text = mountPanel().text()
    expect(text).toContain('诊股失败')
    expect(text).toContain('诊断节点失败')
    expect(text).toContain('技术面分析: 超时')
  })

  it('降级时显示部分降级与降级节点数', () => {
    const store = useDiagnosisStore()
    store.diagnosis = baseView({ degraded: true, failedNodes: ['新闻分析', '政策分析'] })

    const text = mountPanel().text()
    expect(text).toContain('部分降级')
    expect(text).toContain('2')
  })

  it('无诊断且未加载时不渲染任何卡片', () => {
    const wrapper = mountPanel()
    expect(wrapper.find('.diag-view').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('诊股报告')
  })
})
