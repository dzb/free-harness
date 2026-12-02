import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Pinia } from 'pinia'
import { NMessageProvider } from 'naive-ui'
import AppHeader from './AppHeader.vue'
import { useDiagnosisStore } from '../../stores/diagnosis'
import { useNotificationStore } from '../../stores/notification'
import { useUiStore } from '../../stores/ui'

const ok = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

// router-link 桩：避免为主页头引入完整 router
const RouterLinkStub = defineComponent({
  props: { to: { type: [String, Object], default: '' } },
  setup(_, { slots }) {
    return () => h('a', slots.default?.())
  },
})

function mountHeader(pinia: Pinia) {
  const Host = defineComponent({
    setup() {
      return () => h(NMessageProvider, null, { default: () => h(AppHeader) })
    },
  })
  return mount(Host, {
    global: { plugins: [pinia], stubs: { 'router-link': RouterLinkStub } },
    attachTo: document.body,
  })
}

describe('AppHeader', () => {
  let pinia: Pinia

  beforeEach(() => {
    localStorage.clear()
    pinia = createPinia()
    setActivePinia(pinia)
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url === '/api/accounts') {
        return ok({ accounts: [
          { id: 'default', name: '默认账户', investStyle: 'value', cash: '100000', initialCash: '100000' },
        ] })
      }
      if (url === '/api/datafeed') {
        return ok({ topics: {
          QUOTE: true,
          NEWS: { error: 'timeout' },
          KLINE_DAILY: { registered: false },
        } })
      }
      if (url === '/api/tools/invoke') {
        return ok({ tool: 'data_status', ability: 'data-router', elapsedMs: 1,
          result: '路由建议 600519:\n- KLINE: LOCAL_HIT\n- FUNDAMENTALS: LOCAL_HIT\n' })
      }
      if (url === '/api/analysis/health') return ok({ llm: 'configured' })
      return ok({})
    }))
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    document.body.innerHTML = ''
  })

  it('渲染品牌、市场标签与账户选项', async () => {
    const wrapper = mountHeader(pinia)
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('Freeway Harness')
    expect(text).toContain('A股')
    expect(text).toContain('默认账户')
  })

  it('健康点按 topics 映射 ok/fail 状态', async () => {
    const wrapper = mountHeader(pinia)
    await flushPromises()

    const dots = wrapper.findAll('.health-dot')
    expect(dots).toHaveLength(3)
    expect(dots[0].classes()).toContain('ok')      // QUOTE: true
    expect(dots[1].classes()).toContain('fail')    // NEWS: error
    expect(dots[2].classes()).toContain('fail')    // KLINE_DAILY: registered=false
  })

  it('渲染通知栈', async () => {
    const wrapper = mountHeader(pinia)
    await flushPromises()

    const notif = useNotificationStore()
    notif.notifications = [{ type: 'backtest:done', message: '回测完成', time: 0 }]
    await nextTick()

    expect(wrapper.text()).toContain('回测完成')
  })

  it('主题按钮切换 uiStore.isLight', async () => {
    const wrapper = mountHeader(pinia)
    await flushPromises()

    const ui = useUiStore()
    const before = ui.isLight
    const toggle = wrapper.findAll('button').find(
      (b) => b.text().includes('☀') || b.text().includes('☾'))
    expect(toggle).toBeTruthy()
    await toggle!.trigger('click')
    expect(ui.isLight).toBe(!before)
  })

  it('诊股按钮先查 LLM 健康再调用 runDiagnosis', async () => {
    const wrapper = mountHeader(pinia)
    await flushPromises()

    const diag = useDiagnosisStore()
    const run = vi.spyOn(diag, 'runDiagnosis').mockResolvedValue(undefined as never)

    const btn = wrapper.findAll('button').find((b) => b.text() === '诊股')
    expect(btn).toBeTruthy()
    await btn!.trigger('click')
    await flushPromises()

    expect(fetch).toHaveBeenCalledWith('/api/analysis/health')
    expect(run).toHaveBeenCalledWith('600519', 'CN', 'full', 'value')
  })
})
