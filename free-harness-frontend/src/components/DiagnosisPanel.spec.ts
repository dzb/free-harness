import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Pinia } from 'pinia'
import { NMessageProvider } from 'naive-ui'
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

  // useMessage() 需要 NMessageProvider 祖先——用 render 函数包装（与 ChatPanel.spec 同款）
  const mountPanel = () => {
    const Host = defineComponent({
      setup() { return () => h(NMessageProvider, null, { default: () => h(DiagnosisPanel) }) },
    })
    return mount(Host, { global: { plugins: [pinia] } })
  }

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

  // ── 导出报告（GET /api/analysis/{code}/report → {html}）──────

  function exportButton(wrapper: ReturnType<typeof mountPanel>) {
    return wrapper.findAll('button').find((b) => b.text() === '导出报告')!
  }

  it('诊断完成后出现「导出报告」按钮', () => {
    useDiagnosisStore().diagnosis = baseView()
    expect(exportButton(mountPanel())).toBeTruthy()
  })

  it('导出成功：拉 /report 并在新标签打开 HTML blob', async () => {
    const store = useDiagnosisStore()
    store.diagnosis = baseView()
    const fetchMock = vi.fn(async () => ({
      ok: true, status: 200, json: () => Promise.resolve({ html: '<html>报告</html>' }),
    }) as unknown as Response)
    vi.stubGlobal('fetch', fetchMock)
    const createUrl = vi.fn(() => 'blob:report')
    vi.stubGlobal('URL', Object.assign(URL, { createObjectURL: createUrl, revokeObjectURL: vi.fn() }))
    const openSpy = vi.spyOn(window, 'open').mockReturnValue({} as any)

    const wrapper = mountPanel()
    await exportButton(wrapper).trigger('click')
    await flushPromises()

    expect(fetchMock).toHaveBeenCalledWith('/api/analysis/600519/report', undefined)
    expect(createUrl).toHaveBeenCalledTimes(1)
    expect(openSpy).toHaveBeenCalledWith('blob:report', '_blank')
    expect(wrapper.text()).not.toContain('导出报告失败')
    openSpy.mockRestore()
  })

  it('导出失败：后端 error 文案在界面上可见，不静默', async () => {
    const store = useDiagnosisStore()
    store.diagnosis = baseView()
    vi.stubGlobal('fetch', vi.fn(async () => ({
      ok: false, status: 503, json: () => Promise.resolve({ error: 'LLM 未配置' }),
    }) as unknown as Response))
    const openSpy = vi.spyOn(window, 'open').mockReturnValue({} as any)

    const wrapper = mountPanel()
    await exportButton(wrapper).trigger('click')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('导出报告失败')
    expect(text).toContain('LLM 未配置')
    expect(openSpy).not.toHaveBeenCalled()
    openSpy.mockRestore()
  })
})
