import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Pinia } from 'pinia'
import { NDialogProvider } from 'naive-ui'
import SettingsView from './SettingsView.vue'

const ok = (body: unknown, status = 200) => ({
  ok: status < 400,
  status,
  json: () => Promise.resolve(body),
  text: () => Promise.resolve(JSON.stringify(body)),
}) as unknown as Response

function mountSettings(pinia: Pinia) {
  const Host = defineComponent({
    setup() {
      return () => h(NDialogProvider, null, { default: () => h(SettingsView) })
    },
  })
  return mount(Host, { global: { plugins: [pinia] }, attachTo: document.body })
}

describe('SettingsView', () => {
  let pinia: Pinia

  beforeEach(() => {
    localStorage.clear()
    pinia = createPinia()
    setActivePinia(pinia)
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url === '/api/setup/providers') {
        return ok({ providers: [{ id: 'deepseek', label: 'DeepSeek', baseUrl: 'https://api.deepseek.com/v1', fastModel: 'deepseek-v4-flash', deepModel: 'deepseek-v4-pro' }] })
      }
      if (url === '/api/setup') {
        return ok({
          llm: { configured: false, masked: null, providerId: 'deepseek', baseUrl: 'https://api.deepseek.com/v1', fastModel: 'deepseek-v4-flash', deepModel: 'deepseek-v4-pro' },
          search: { configured: false, masked: null, baseUrl: '', backends: ['ddg'] },
          webTools: { enabled: false },
        })
      }
      if (url === '/api/settings/web') {
        return ok({ enabled: false, configured: false, backends: ['ddg'], authoritativeDomains: [] })
      }
      if (url === '/api/settings/tui') {
        return ok({ traceExpanded: false, activeAccount: 'default', theme: 'default' })
      }
      if (url === '/api/runtime/build-info') {
        return ok({ version: '0.1.13', commit: 'abcdef1234567890', branch: 'main', builtAt: '2026-12-08T00:00:00Z', dirty: false, javaVersion: '25' })
      }
      if (url === '/api/tools/mcp/status') return ok({ enabled: false, servers: [] })
      if (url === '/healthz') return ok({ status: 'ok' })
      if (url === '/api/setup/llm') return ok({ applied: true })
      if (url === '/api/setup/test') return ok({ ok: true, detail: 'ok', latencyMs: 1 })
      if (url === '/api/accounts') return ok({ accounts: [] })
      return ok({})
    }))
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    document.body.innerHTML = ''
  })

  it('渲染模型/联网设置与系统信息', async () => {
    const wrapper = mountSettings(pinia)
    await flushPromises()

    expect(wrapper.text()).toContain('模型服务')
    expect(wrapper.text()).toContain('联网搜索')
    expect(wrapper.text()).toContain('DeepSeek')

    const systemTab = wrapper.findAll('.n-tabs-tab').find((t) => t.text().includes('系统'))
    expect(systemTab).toBeTruthy()
    await systemTab!.trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('0.1.13')
    expect(wrapper.text()).toContain('abcdef123456')
    expect(wrapper.text()).toContain('服务健康')
    wrapper.unmount()
  })

  it('外观：切换亮色并持久化', async () => {
    const wrapper = mountSettings(pinia)
    await flushPromises()

    const chatTab = wrapper.findAll('.n-tabs-tab').find((t) => t.text().includes('对话与界面'))
    expect(chatTab).toBeTruthy()
    await chatTab!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('外观')

    const light = wrapper.findAll('button').find((b) => b.text().includes('亮色'))
    expect(light).toBeTruthy()
    await light!.trigger('click')
    expect(localStorage.getItem('fh-theme')).toBe('light')
    wrapper.unmount()
  })

  it('数据导出 Tab 渲染四类导出', async () => {
    const wrapper = mountSettings(pinia)
    await flushPromises()

    const exportTab = wrapper.findAll('.n-tabs-tab').find((t) => t.text().includes('数据导出'))
    expect(exportTab).toBeTruthy()
    await exportTab!.trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('对话记录')
    expect(wrapper.text()).toContain('诊断历史')
    expect(wrapper.text()).toContain('持仓与成交')
    expect(wrapper.text()).toContain('回测与报告')
    wrapper.unmount()
  })

  it('保存模型 Key 调用 /api/setup/llm', async () => {
    const wrapper = mountSettings(pinia)
    await flushPromises()

    const keyInputs = wrapper.findAll('input[type="password"]')
    expect(keyInputs.length).toBeGreaterThan(0)
    await keyInputs[0].setValue('sk-test-key-123')
    const save = wrapper.findAll('button').find((b) => b.text().includes('保存并测试'))
    expect(save).toBeTruthy()
    await save!.trigger('click')
    await flushPromises()

    const call = vi.mocked(fetch).mock.calls.find(([url]) => String(url) === '/api/setup/llm')
    expect(call).toBeTruthy()
    expect(String(call?.[1]?.body)).toContain('sk-test-key-123')
    expect(wrapper.text()).toContain('已保存并热生效')
    wrapper.unmount()
  })
})
