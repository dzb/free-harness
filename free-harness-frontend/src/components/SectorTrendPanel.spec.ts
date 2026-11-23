import { afterEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { NMessageProvider } from 'naive-ui'
import SectorTrendPanel from './SectorTrendPanel.vue'
import { apiGet } from '../api/client'

vi.mock('../api/client', () => ({ apiGet: vi.fn() }))

const trendBody = (hottest: unknown[]) => ({
  source: 'eastmoney',
  type: 'concept',
  days: [
    {
      date: '2026-11-20',
      sectors: [
        { name: '半导体', changePct: 1.23, stockCount: 42, leader: '600001' },
        { name: '白酒', changePct: -0.86, stockCount: 18, leader: '600519' },
      ],
    },
  ],
  hottest,
})

// useMessage() 需要 NMessageProvider 祖先——用 render 函数包装，避免模板编译器依赖
function mountPanel() {
  const Host = defineComponent({
    setup() {
      return () => h(NMessageProvider, null, { default: () => h(SectorTrendPanel) })
    },
  })
  return mount(Host, { attachTo: document.body })
}

const cells = (wrapper: ReturnType<typeof mountPanel>) =>
  wrapper.findAll('tbody tr').map((tr) => tr.findAll('td').map((td) => td.text()))

describe('SectorTrendPanel', () => {
  afterEach(() => {
    vi.mocked(apiGet).mockReset()
    document.body.innerHTML = ''
  })

  it('挂载即拉取 concept 趋势并按 heat 降序渲染', async () => {
    vi.mocked(apiGet).mockResolvedValue(trendBody([
      { name: '白酒', heat: 40, appearanceDays: 3, avgChangePct: -0.86 },
      { name: '半导体', heat: 88, appearanceDays: 7, avgChangePct: 1.23 },
    ]))

    const wrapper = mountPanel()
    await flushPromises()

    expect(apiGet).toHaveBeenCalledWith(
      '/api/sectors/trend?days=30&type=concept&source=eastmoney&topN=10')
    expect(wrapper.text()).toContain('板块趋势（近 30 日）')

    // 后端乱序也要按 heat 降序：半导体(88) 在白酒(40) 之前
    expect(cells(wrapper)).toEqual([
      ['1', '半导体', '88', '7天', '+1.23%'],
      ['2', '白酒', '40', '3天', '-0.86%'],
    ])
  })

  it('平均涨幅红涨绿跌配色正确', async () => {
    vi.mocked(apiGet).mockResolvedValue(trendBody([
      { name: '半导体', heat: 88, appearanceDays: 7, avgChangePct: 1.23 },
      { name: '白酒', heat: 40, appearanceDays: 3, avgChangePct: -0.86 },
      { name: '银行', heat: 20, appearanceDays: 1, avgChangePct: 0 },
    ]))

    const wrapper = mountPanel()
    await flushPromises()

    const pctCell = (text: string) =>
      wrapper.findAll('tbody td').find((td) => td.text() === text)
    expect(pctCell('+1.23%')?.classes()).toContain('tc-up')
    expect(pctCell('-0.86%')?.classes()).toContain('tc-down')
    expect(pctCell('0.00%')?.classes()).toContain('tc-muted')
  })

  it('空数据显示采集提示', async () => {
    vi.mocked(apiGet).mockResolvedValue(trendBody([]))

    const wrapper = mountPanel()
    await flushPromises()

    expect(wrapper.text()).toContain('暂无板块趋势数据')
    expect(wrapper.text()).toContain('需先采集板块快照')
  })

  it('请求失败弹错误提示且不崩', async () => {
    vi.mocked(apiGet).mockRejectedValue(new Error('HTTP 500'))

    const wrapper = mountPanel()
    await flushPromises()

    expect(wrapper.text()).toContain('暂无板块趋势数据')
    expect(document.body.textContent).toContain('板块趋势加载失败：HTTP 500')
  })
})
