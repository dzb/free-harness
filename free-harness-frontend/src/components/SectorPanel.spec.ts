import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import SectorPanel from './SectorPanel.vue'

const okResponse = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

describe('SectorPanel', () => {
  beforeEach(() => {
    vi.stubGlobal('fetch', vi.fn())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('挂载即拉取并渲染加速度行', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({
      entries: [
        { name: '半导体', heat: 88.5, delta: 12, trend: '资金流入', avgChange: 1.2, consecutiveDays: 3 },
        { name: '白酒', heat: 40, delta: -11, trend: '退潮', avgChange: -0.8, consecutiveDays: 0 },
      ],
    }))

    const wrapper = mount(SectorPanel)
    await flushPromises()

    expect(fetch).toHaveBeenCalledWith('/api/sectors/acceleration?days=5&topN=30')
    const text = wrapper.text()
    expect(text).toContain('半导体')
    expect(text).toContain('+12')
    expect(text).toContain('3天')
    expect(text).toContain('退潮')
  })

  it('空数据显示采集提示', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({ entries: [] }))

    const wrapper = mount(SectorPanel)
    await flushPromises()

    expect(wrapper.text()).toContain('暂无板块数据')
  })
})
