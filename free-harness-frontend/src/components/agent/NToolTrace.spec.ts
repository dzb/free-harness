import { describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import NToolTrace from './NToolTrace.vue'

describe('NToolTrace', () => {
  it('无工具调用时不渲染', () => {
    const wrapper = mount(NToolTrace, { props: { tools: [] } })
    expect(wrapper.find('.tool-trace').exists()).toBe(false)
  })

  it('渲染调用次数、工具名与耗时；args 为 null 时隐藏参数行', async () => {
    const wrapper = mount(NToolTrace, {
      props: {
        tools: [
          { tool: 'get_kline', argsSummary: '{"code":"600519"}', resultSummary: '200 bars', elapsedMs: 12 },
          { tool: 'web_search', argsSummary: 'null', resultSummary: '', elapsedMs: 7 },
        ],
      },
    })

    expect(wrapper.text()).toContain('工具轨迹（2 次调用）')

    // NCollapseItem 内容是懒挂载的：点 header-main 展开后再断言
    await wrapper.find('.n-collapse-item__header-main').trigger('click')
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('get_kline')
    expect(text).toContain('12ms')
    expect(text).toContain('200 bars')
    expect(text).toContain('web_search')
    expect(text).not.toContain('null')
  })
})
