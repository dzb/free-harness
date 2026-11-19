import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Pinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { Router } from 'vue-router'
import SetupView from './SetupView.vue'

const ok = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

function baseStatus(overrides: Record<string, unknown> = {}) {
  return {
    stage: 'pending',
    ready: false,
    mode: 'fast',
    sinceDate: '2025-11-19',
    llm: { configured: false },
    indexCount: 5000,
    benchmarkReady: true,
    watchlist: [
      { code: '600519', name: '贵州茅台', klineReady: false, fundamentalsReady: false, skipped: false },
      { code: '000333', name: '美的集团', klineReady: true, fundamentalsReady: true, skipped: false },
    ],
    skipped: [],
    phases: {},
    ...overrides,
  }
}

describe('SetupView', () => {
  let pinia: Pinia
  let router: Router

  beforeEach(async () => {
    setActivePinia(createPinia())
    pinia = createPinia()
    router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/', component: { template: '<div />' }, meta: { title: '首页', icon: '🏠' } },
        { path: '/setup', component: SetupView },
        { path: '/chat', component: { template: '<div />' }, meta: { title: '对话', icon: '💬' } },
      ],
    })
    await router.push('/setup')
    await router.isReady()
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      if (String(input) === '/api/boot/status') return ok(baseStatus())
      return ok({})
    }))
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  const mountView = () => mount(SetupView, {
    global: { plugins: [pinia, router] },
  })

  it('LLM 未配置时可输入 API Key 保存并热生效', async () => {
    let configured = false
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      if (url === '/api/boot/status') return ok(baseStatus({ llm: { configured } }))
      if (url === '/api/setup/llm' && init?.method === 'POST') {
        configured = true
        return ok({ applied: true, configured: true, masked: '…7890' })
      }
      return ok({})
    })
    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('input[type="password"]').setValue('sk-1234567890')
    const save = wrapper.findAll('button').find((b) => b.text() === '保存')
    expect(save).toBeTruthy()
    await save!.trigger('click')
    await flushPromises()

    expect(fetch).toHaveBeenCalledWith('/api/setup/llm', expect.objectContaining({ method: 'POST' }))
    const init = vi.mocked(fetch).mock.calls.find((c) => String(c[0]) === '/api/setup/llm')![1] as RequestInit
    expect(JSON.parse(init.body as string).apiKey).toBe('sk-1234567890')
    expect(wrapper.text()).toContain('已保存并生效')
    // 热生效后状态刷新，LLM 卡片消失
    expect(wrapper.find('input[type="password"]').exists()).toBe(false)
  })

  it('空 API Key 不提交', async () => {
    const wrapper = mountView()
    await flushPromises()
    vi.mocked(fetch).mockClear()

    await wrapper.findAll('button').find((b) => b.text() === '保存')!.trigger('click')
    await flushPromises()

    expect(vi.mocked(fetch).mock.calls.some((c) => String(c[0]) === '/api/setup/llm')).toBe(false)
    expect(wrapper.text()).toContain('请输入 API Key')
  })

  it('LLM 未配置时显示指引，渲染自选与逐股状态', async () => {
    const wrapper = mountView()
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('配置 LLM API Key')
    expect(text).toContain('贵州茅台')
    expect(text).toContain('600519')
    expect(text).toContain('K线…')
    expect(text).toContain('基本面…')
  })

  it('点击开始准备 → POST /api/boot/start', async () => {
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL, init?: RequestInit) => {
      if (String(input) === '/api/boot/status') return ok(baseStatus())
      if (String(input) === '/api/boot/start' && init?.method === 'POST') {
        return ok(baseStatus({ stage: 'collecting' }))
      }
      return ok({})
    })

    const wrapper = mountView()
    await flushPromises()

    const start = wrapper.findAll('button').find((b) => b.text().includes('开始准备'))
    expect(start).toBeTruthy()
    await start!.trigger('click')
    await flushPromises()

    expect(fetch).toHaveBeenCalledWith('/api/boot/start', expect.objectContaining({ method: 'POST' }))
    expect(wrapper.text()).toContain('采集进度')
  })

  it('添加自选代码', async () => {
    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('input[placeholder="6 位代码"]').setValue('601318')
    const add = wrapper.findAll('button').find((b) => b.text() === '添加')
    await add!.trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('601318')
  })

  it('已就绪时不自动跳转；「返回主界面」可一键回主界面', async () => {
    vi.mocked(fetch).mockResolvedValue(ok(baseStatus({ ready: true, stage: 'ready' })))
    const replace = vi.spyOn(router, 'replace')
    const push = vi.spyOn(router, 'push')

    const wrapper = mountView()
    await flushPromises()

    expect(replace).not.toHaveBeenCalled()
    const back = wrapper.find('.back')
    expect(back.exists()).toBe(true)
    expect(back.attributes('href')).toBe('/')
    await back.trigger('click')
    await flushPromises()
    expect(push).toHaveBeenCalledWith('/')
  })

  it('未就绪时也可返回（显式逃生口）', async () => {
    const wrapper = mountView()
    await flushPromises()

    const back = wrapper.find('.back')
    expect(back.exists()).toBe(true)
    expect(back.attributes('href')).toBe('/')
  })

  it('未就绪时离开准备页 → POST /api/boot/defer（P2-A 自动准备）', async () => {
    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('.back').trigger('click')
    await flushPromises()

    expect(vi.mocked(fetch).mock.calls
      .some((c) => String(c[0]) === '/api/boot/defer' && (c[1] as RequestInit)?.method === 'POST'))
      .toBe(true)
    expect(vi.mocked(fetch).mock.calls.some((c) => String(c[0]) === '/api/boot/start')).toBe(false)
  })

  it('已就绪时离开准备页不再 defer（数据已经齐了）', async () => {
    vi.mocked(fetch).mockResolvedValue(ok(baseStatus({ ready: true, stage: 'ready' })))
    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('.back').trigger('click')
    await flushPromises()

    expect(vi.mocked(fetch).mock.calls.some((c) => String(c[0]) === '/api/boot/defer')).toBe(false)
  })

  it('返回目标跟随来源页（?from=）', async () => {
    await router.push('/setup?from=%2Fchat')

    const wrapper = mountView()
    await flushPromises()

    const back = wrapper.find('.back')
    expect(back.attributes('href')).toBe('/chat')

    const push = vi.spyOn(router, 'push')
    await back.trigger('click')
    await flushPromises()
    expect(push).toHaveBeenCalledWith('/chat')
  })

  it('非法 from 回退主界面（防开放重定向）', async () => {
    await router.push('/setup?from=%2Fsetup%3Ffrom%3D%252Fchat')

    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('.back').attributes('href')).toBe('/')
  })

  it('返回链接高亮来源页名称', async () => {
    await router.push('/setup?from=%2Fchat')

    const wrapper = mountView()
    await flushPromises()

    const label = wrapper.find('.back-page')
    expect(label.exists()).toBe(true)
    expect(label.text()).toBe('对话')
    expect(wrapper.find('.back-icon').text()).toBe('💬')
    expect(wrapper.find('.back-icon').attributes('title')).toBe('对话')
  })

  it('无 from 时高亮首页', async () => {
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('.back-page').text()).toBe('首页')
    expect(wrapper.find('.back-icon').text()).toBe('🏠')
    expect(wrapper.find('.back-icon').attributes('title')).toBe('首页')
  })

  it('返回链接键盘可达：锚点可聚焦、Enter 返回来源页', async () => {
    await router.push('/setup?from=%2Fchat')

    const wrapper = mountView()
    await flushPromises()

    const back = wrapper.find('.back')
    expect(back.element.tagName).toBe('A')       // 原生锚点 → Tab 可聚焦
    expect(back.attributes('role')).toBe('link')
    expect(back.attributes('tabindex')).toBe('0')
    expect(back.attributes('aria-label')).toBe('返回对话页面')

    const push = vi.spyOn(router, 'push')
    await back.trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(push).toHaveBeenCalledWith('/chat')
  })

  it('点击/Enter 有 160ms 按下反馈', async () => {
    await router.push('/setup?from=%2Fchat')

    const wrapper = mountView()
    await flushPromises()

    const back = wrapper.find('.back')
    const push = vi.spyOn(router, 'push')
    vi.useFakeTimers()
    try {
      await back.trigger('keydown', { key: 'Enter' })
      expect(back.classes()).toContain('pressed')
      expect(push).toHaveBeenCalledWith('/chat')
      vi.advanceTimersByTime(200)
      await wrapper.vm.$nextTick()
      expect(back.classes()).not.toContain('pressed')
    } finally {
      vi.useRealTimers()
    }
  })

  it('采集进度按嵌套 phases 汇总（后端 compactPhases 形状）', async () => {
    vi.mocked(fetch).mockResolvedValue(ok(baseStatus({
      stage: 'collecting',
      phases: {
        status: 'running',
        phases: {
          kline_daily: { status: 'running', completed: 25, total: 100 },
          fundamentals: { status: 'running', completed: 25, total: 100 },
        },
      },
    })))
    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.text()).toContain('采集进度 25%')
    expect(wrapper.find('.bar-in').attributes('style')).toContain('width: 25%')
    wrapper.unmount()
  })

  it('检查并补数据：已就绪时不动（幂等）', async () => {
    vi.mocked(fetch).mockResolvedValue(ok(baseStatus({ ready: true, stage: 'ready' })))
    const wrapper = mountView()
    await flushPromises()
    vi.mocked(fetch).mockClear()

    const btn = wrapper.findAll('button').find((b) => b.text().includes('检查并补数据'))
    expect(btn).toBeTruthy()
    await btn!.trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('数据已就绪，无需补采')
    expect(vi.mocked(fetch).mock.calls.some((c) => String(c[0]) === '/api/boot/start')).toBe(false)
  })

  it('检查并补数据：采集中只观察不重启', async () => {
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL) => {
      if (String(input) === '/api/boot/status') return ok(baseStatus({ stage: 'collecting' }))
      return ok({})
    })
    const wrapper = mountView()
    await flushPromises()
    vi.mocked(fetch).mockClear()

    await wrapper.findAll('button').find((b) => b.text().includes('检查并补数据'))!.trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('正在采集中')
    expect(vi.mocked(fetch).mock.calls.some((c) => String(c[0]) === '/api/boot/start')).toBe(false)
    wrapper.unmount()
  })

  it('检查并补数据：缺数据时启动补采', async () => {
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL, init?: RequestInit) => {
      if (String(input) === '/api/boot/status') return ok(baseStatus())
      if (String(input) === '/api/boot/start' && init?.method === 'POST') {
        return ok(baseStatus({ stage: 'collecting' }))
      }
      return ok({})
    })
    const wrapper = mountView()
    await flushPromises()
    vi.mocked(fetch).mockClear()

    await wrapper.findAll('button').find((b) => b.text().includes('检查并补数据'))!.trigger('click')
    await flushPromises()

    expect(vi.mocked(fetch).mock.calls.some((c) => String(c[0]) === '/api/boot/start')).toBe(true)
    expect(wrapper.text()).toContain('已启动补采')
    wrapper.unmount()
  })
})
