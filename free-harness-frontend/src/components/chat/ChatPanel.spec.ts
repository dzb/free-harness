import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Pinia } from 'pinia'
import { NMessageProvider } from 'naive-ui'
import ChatPanel from './ChatPanel.vue'

const ok = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

function sseResponse(chunks: string[]): Response {
  const encoder = new TextEncoder()
  let i = 0
  const body = new ReadableStream<Uint8Array>({
    pull(controller) {
      if (i < chunks.length) controller.enqueue(encoder.encode(chunks[i++]))
      else controller.close()
    },
  })
  return {
    ok: true,
    status: 200,
    body,
    headers: { get: (name: string) => name.toLowerCase() === 'content-type' ? 'text/event-stream' : null },
  } as unknown as Response
}

/** 可控 EventSource 桩：记录 URL，手动 emit 事件驱动流式渲染。 */
class FakeEventSource {
  static instances: FakeEventSource[] = []
  url: string
  onmessage: ((e: MessageEvent) => void) | null = null
  onerror: (() => void) | null = null
  closed = false

  constructor(url: string) {
    this.url = url
    FakeEventSource.instances.push(this)
  }

  close() { this.closed = true }

  emit(payload: unknown) {
    this.onmessage?.({ data: JSON.stringify(payload) } as MessageEvent)
  }
}

function mountChat(pinia: Pinia) {
  const Host = defineComponent({
    setup() {
      return () => h(NMessageProvider, null, { default: () => h(ChatPanel) })
    },
  })
  return mount(Host, { global: { plugins: [pinia] }, attachTo: document.body })
}

function historyResponse(messages: unknown[], sessions: unknown[] = []) {
  return ok({ sessions, current: undefined, messages })
}

describe('ChatPanel', () => {
  let pinia: Pinia

  beforeEach(() => {
    localStorage.clear()
    pinia = createPinia()
    setActivePinia(pinia)
    FakeEventSource.instances = []
    vi.stubGlobal('EventSource', FakeEventSource)
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url.startsWith('/api/chat/history')) return historyResponse([])
      return ok({})
    }))
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    document.body.innerHTML = ''
  })

  it('从后端恢复历史消息（不显示欢迎语）', async () => {
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url.startsWith('/api/chat/history')) {
        return historyResponse([
          { role: 'user', content: '茅台怎么样', timestamp: 1 },
          { role: 'assistant', content: '分析结果：持有多头', timestamp: 2 },
        ], [{ sessionId: 'sess_1', messageCount: 2, preview: '茅台怎么样' }])
      }
      return ok({})
    })

    const wrapper = mountChat(pinia)
    await flushPromises()

    const text = wrapper.text()
    expect(text).toContain('茅台怎么样')
    expect(text).toContain('分析结果：持有多头')
    expect(text).not.toContain('智能选股助手')
  })

  it('刷新后恢复未决审批卡（重启续跑入口）', async () => {
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url.startsWith('/api/chat/history')) {
        return ok({
          current: 'sess_1',
          sessions: [{ sessionId: 'sess_1', messageCount: 1, preview: '写一下' }],
          messages: [{ role: 'user', content: '把这条记下来', timestamp: 1 }],
        })
      }
      if (url.startsWith('/api/chat/hitl/pending')) {
        return ok({
          pending: [{
            batchId: 'b-1',
            degraded: false,
            calls: [{
              toolCallId: 'call-1', toolName: 'memory_write',
              title: '写入长期记忆', summary: 'key=k', toolArgsJson: '{"key":"k"}',
              reason: 'owner=memory', alwaysAsk: false, decided: false,
            }],
          }],
        })
      }
      if (url.startsWith('/api/chat/hitl/respond')) {
        return sseResponse([
          'data: {"status":"reset","runId":"run_1"}\n\n',
          'data: {"status":"start","runId":"run_1"}\n\n',
          'data: {"status":"block_start","runId":"run_1","index":0,"blockType":"text"}\n\n',
          'data: {"status":"block_delta","runId":"run_1","index":0,"text":"恢复结果"}\n\n',
          'data: {"status":"result","runId":"run_1","data":{"type":"TEXT","text":"恢复结果"}}\n\n',
          'data: {"status":"done","runId":"run_1"}\n\n',
        ])
      }
      return ok({})
    })

    const wrapper = mountChat(pinia)
    await flushPromises()

    expect(wrapper.text()).toContain('待你批准')
    expect(wrapper.text()).toContain('写入长期记忆')
    expect(wrapper.text()).toContain('批准执行')

    await wrapper.findAll('button').find((b) => b.text().includes('批准'))!.trigger('click')
    await flushPromises()
    await new Promise((resolve) => setTimeout(resolve, 0))
    await flushPromises()
    expect(wrapper.text()).toContain('恢复结果')
  })

  it('恢复当前会话目标并可暂停', async () => {
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url.startsWith('/api/chat/history')) {
        return ok({
          current: 'sess_1',
          sessions: [{ sessionId: 'sess_1', messageCount: 1, preview: '估值' }],
          messages: [{ role: 'user', content: '帮我跟踪估值', timestamp: 1 }],
        })
      }
      if (url.startsWith('/api/goals/update')) {
        return ok({ goal: {
          id: 'g-1', sessionId: 'sess_1', objective: '完成估值研究',
          status: 'paused', progress: '读完财报', nextStep: '补一致预期',
        } })
      }
      if (url.startsWith('/api/goals')) {
        return ok({ goal: {
          id: 'g-1', sessionId: 'sess_1', objective: '完成估值研究',
          status: 'pursuing', progress: '读完财报', nextStep: '补一致预期',
        } })
      }
      return ok({})
    })
    const wrapper = mountChat(pinia)
    await flushPromises()

    expect(wrapper.text()).toContain('完成估值研究')
    expect(wrapper.text()).toContain('进度：读完财报')
    const pause = wrapper.findAll('button').find((b) => b.text().includes('暂停'))
    expect(pause).toBeTruthy()
    await pause!.trigger('click')
    await flushPromises()

    const call = vi.mocked(fetch).mock.calls.find(([url]) => String(url).includes('/api/goals/update'))
    expect(call).toBeTruthy()
    expect(String(call?.[1]?.body)).toContain('"status":"paused"')
    expect(wrapper.text()).toContain('已暂停')
    wrapper.unmount()
  })

  it('多模态入口：相机与语音按钮渲染', async () => {
    const wrapper = mountChat(pinia)
    await flushPromises()

    expect(wrapper.find('input[capture="environment"]').exists()).toBe(true)
    const buttons = wrapper.findAll('button').map((b) => b.text())
    expect(buttons.some((t) => t.includes('📷'))).toBe(true)
    expect(buttons.some((t) => t.includes('🎤'))).toBe(true)
    wrapper.unmount()
  })

  it('语音输入：浏览器识别结果写入输入框', async () => {
    class FakeSpeechRecognition {
      lang = ''
      interimResults = true
      continuous = true
      onresult: ((event: any) => void) | null = null
      onerror: ((event: any) => void) | null = null
      onend: (() => void) | null = null
      start() {
        this.onresult?.({
          resultIndex: 0,
          results: [{ isFinal: true, 0: { transcript: '茅台怎么样' } }],
        })
      }
      stop() { this.onend?.() }
    }
    vi.stubGlobal('SpeechRecognition', FakeSpeechRecognition)
    const wrapper = mountChat(pinia)
    await flushPromises()

    const mic = wrapper.findAll('button').find((b) => b.text().includes('🎤'))
    expect(mic).toBeTruthy()
    expect((mic!.element as HTMLButtonElement).disabled).toBe(false)
    await mic!.trigger('click')
    await flushPromises()

    expect((wrapper.find('textarea').element as HTMLTextAreaElement).value)
      .toContain('茅台怎么样')
    wrapper.unmount()
  })

  it('空历史显示欢迎语', async () => {
    const wrapper = mountChat(pinia)
    await flushPromises()

    expect(wrapper.text()).toContain('智能选股助手')
  })

  it('发送消息 → 打开 SSE 流 → 增量与最终结果渲染', async () => {
    const wrapper = mountChat(pinia)
    await flushPromises()

    await wrapper.find('textarea').setValue('茅台怎么样')
    const send = wrapper.findAll('button').find((b) => b.text().includes('发送'))
    expect(send).toBeTruthy()
    await send!.trigger('click')
    await flushPromises()

    // 用户消息立即上屏
    expect(wrapper.text()).toContain('茅台怎么样')
    // SSE 打开且消息编码进 URL
    expect(FakeEventSource.instances).toHaveLength(1)
    const es = FakeEventSource.instances[0]
    const decoded = decodeURIComponent(es.url)
    expect(decoded).toContain('/api/chat/stream?userId=')
    expect(decoded).toContain('message=茅台怎么样')

    // 流式增量
    es.emit({ status: 'delta', text: '分批' })
    es.emit({ status: 'delta', text: '向上' })
    await flushPromises()
    expect(wrapper.text()).toContain('分批向上')

    // 最终结果替换内容
    es.emit({ status: 'result', data: { type: 'TEXT', text: '最终结论：持有' } })
    await flushPromises()
    expect(wrapper.text()).toContain('最终结论：持有')
    expect(es.closed).toBe(true)
  })

  it('工具事件生成轨迹卡', async () => {
    const wrapper = mountChat(pinia)
    await flushPromises()

    await wrapper.find('textarea').setValue('查一下K线')
    await wrapper.findAll('button').find((b) => b.text().includes('发送'))!.trigger('click')
    await flushPromises()

    const es = FakeEventSource.instances[0]
    es.emit({ status: 'tool', tool: 'get_kline', argsSummary: '{"code":"600519"}', elapsedMs: 12 })
    await flushPromises()

    expect(wrapper.text()).toContain('工具轨迹（1 次调用）')
  })

  it('运行中插话：输入保持可用，POST 到 /api/chat/steer 并本地标记', async () => {
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url.startsWith('/api/chat/history')) return historyResponse([])
      if (url.startsWith('/api/chat/steer')) return ok({ steered: true, queuedSteers: 1 })
      return ok({})
    })
    const wrapper = mountChat(pinia)
    await flushPromises()

    await wrapper.find('textarea').setValue('写一段长分析')
    await wrapper.findAll('button').find((b) => b.text().includes('发送'))!.trigger('click')
    await flushPromises()

    // 运行中输入不再禁用（插话入口与停止按钮并存）
    const input = wrapper.find('textarea')
    expect((input.element as HTMLTextAreaElement).disabled).toBe(false)
    await input.setValue('重点看风险')
    const steer = wrapper.findAll('button').find((b) => b.text().includes('插话'))
    expect(steer).toBeTruthy()
    await steer!.trigger('click')
    await flushPromises()

    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('/api/chat/steer')))
      .toBe(true)
    const call = vi.mocked(fetch).mock.calls.find(([url]) => String(url).includes('/api/chat/steer'))
    expect(String(call?.[1]?.body)).toContain('重点看风险')
    expect(wrapper.text()).toContain('[插话] 重点看风险')
  })

  it('运行中排队：POST /api/chat/queue 并显示排队占位', async () => {
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      if (url.startsWith('/api/chat/history')) return historyResponse([])
      if (url.startsWith('/api/chat/queue')) {
        if (init?.method === 'POST') return ok({ queued: true, queueId: 'q-1', sessionId: 'sess_1' })
        if (init?.method === 'DELETE') return ok({ cleared: true })
        return ok({ state: 'queued', queueId: 'q-1', sessionId: 'sess_1', preview: '再查一下' })
      }
      return ok({})
    })
    const wrapper = mountChat(pinia)
    await flushPromises()

    await wrapper.find('textarea').setValue('先看一下')
    await wrapper.findAll('button').find((b) => b.text().includes('发送'))!.trigger('click')
    await flushPromises()
    await wrapper.find('textarea').setValue('再查一下')
    const queue = wrapper.findAll('button').find((b) => b.text().includes('排队'))
    expect(queue).toBeTruthy()
    await queue!.trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('[排队] 再查一下')
    expect(wrapper.text()).toContain('已排队')
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('/api/chat/queue')))
      .toBe(true)
    const call = vi.mocked(fetch).mock.calls.find(([url]) => String(url).includes('/api/chat/queue'))
    expect(String(call?.[1]?.body)).toContain('再查一下')
    wrapper.unmount()
  })

  it('搜索消息：调用 /api/chat/search 并展示片段', async () => {
    vi.mocked(fetch).mockImplementation(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url.startsWith('/api/chat/history')) return historyResponse([])
      if (url.startsWith('/api/chat/search')) {
        return ok({ count: 1, hits: [{
          sessionId: 'sess_1', sessionTitle: '估值研究', role: 'assistant',
          messageIndex: 1, timestamp: '2026-12-01T10:01:00',
          snippet: '茅台估值结论：中性',
        }] })
      }
      return ok({})
    })
    const wrapper = mountChat(pinia)
    await flushPromises()

    const searchBtn = wrapper.findAll('button').find((b) => b.text().includes('🔍'))
    expect(searchBtn).toBeTruthy()
    await searchBtn!.trigger('click')
    await flushPromises()

    const input = document.body.querySelector('input[placeholder^="输入关键词"]') as HTMLInputElement
    expect(input).toBeTruthy()
    input.value = '茅台'
    input.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()
    const buttons = Array.from(document.body.querySelectorAll('button'))
    const run = buttons.find((b) => b.textContent?.trim() === '搜索') as HTMLButtonElement
    expect(run).toBeTruthy()
    run.click()
    await new Promise((r) => setTimeout(r, 50))
    await flushPromises()

    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('/api/chat/search')))
      .toBe(true)
    wrapper.unmount()
  })

  it('停止等待：请求服务端停止并关闭 SSE', async () => {
    const wrapper = mountChat(pinia)
    await flushPromises()

    await wrapper.find('textarea').setValue('写一段长分析')
    await wrapper.findAll('button').find((b) => b.text().includes('发送'))!.trigger('click')
    await flushPromises()

    const es = FakeEventSource.instances[0]
    const stop = wrapper.findAll('button').find((b) => b.text().includes('停止'))
    expect(stop).toBeTruthy()
    await stop!.trigger('click')
    await flushPromises()

    expect(es.closed).toBe(true)
    expect(wrapper.text()).toContain('已停止当前回答')
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes('/api/chat/stop')))
      .toBe(true)
  })
})
