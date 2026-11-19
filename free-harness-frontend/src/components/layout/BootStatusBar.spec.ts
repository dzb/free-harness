import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Pinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { Router } from 'vue-router'
import BootStatusBar from './BootStatusBar.vue'

const ok = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

function status(overrides: Record<string, unknown> = {}) {
  return {
    stage: 'ready',
    ready: true,
    llm: { configured: true },
    watchlist: [{ code: '600519', name: '贵州茅台', klineReady: true, fundamentalsReady: true, skipped: false }],
    phases: {},
    background: { stage: 'done' },
    ...overrides,
  }
}

describe('BootStatusBar', () => {
  let pinia: Pinia
  let router: Router

  beforeEach(async () => {
    setActivePinia(createPinia())
    pinia = createPinia()
    router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/', component: { template: '<div />' } },
        { path: '/setup', component: { template: '<div />' } },
      ],
    })
    await router.push('/')
    await router.isReady()
    vi.stubGlobal('fetch', vi.fn(async () => ok(status())))
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  const mountBar = () => mount(BootStatusBar, { global: { plugins: [pinia, router] } })

  it('就绪且后台完成时不显示', async () => {
    const wrapper = mountBar()
    await flushPromises()
    expect(wrapper.find('.boot-bar').exists()).toBe(false)
  })

  it('首启未完成时显示并链接准备页', async () => {
    vi.mocked(fetch).mockResolvedValue(ok(status({
      ready: false, stage: 'pending', background: { stage: 'pending' },
    })))
    const wrapper = mountBar()
    await flushPromises()

    expect(wrapper.find('.boot-bar').exists()).toBe(true)
    expect(wrapper.text()).toContain('首次启动准备未完成')
    const href = wrapper.find('a').attributes('href') || ''
    expect(href.startsWith('/setup')).toBe(true)
    expect(href).toContain('from=')
  })

  it('后台补数运行中显示进度', async () => {
    vi.mocked(fetch).mockResolvedValue(ok(status({
      phases: { status: 'running', phases: { kline_daily: { status: 'running', completed: 30, total: 100 } } },
      background: { stage: 'running' },
    })))
    const wrapper = mountBar()
    await flushPromises()

    expect(wrapper.text()).toContain('后台补齐全市场数据')
    expect(wrapper.text()).toContain('30%')
    wrapper.unmount()
  })

  it('已就绪但后台在跑时提供「查看准备页」入口（只跳转）', async () => {
    vi.mocked(fetch).mockResolvedValue(ok(status({
      background: { stage: 'running' },
      phases: { status: 'running', phases: { kline_daily: { status: 'running', completed: 1, total: 10 } } },
    })))
    const wrapper = mountBar()
    await flushPromises()

    const link = wrapper.find('a')
    expect(link.exists()).toBe(true)
    expect(link.text()).toContain('查看准备进度')
    expect(link.attributes('href')?.startsWith('/setup')).toBe(true)
    wrapper.unmount()
  })
})
