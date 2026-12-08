import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { NMessageProvider } from 'naive-ui'
import NApprovalCard from './NApprovalCard.vue'

const okResponse = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

type CardProps = {
  sessionId: string
  batchId?: string
  cards?: Array<Record<string, any>>
  toolCallId?: string
  toolName?: string
  toolArgsJson?: string
}

const cardProps: CardProps = {
  sessionId: 's1',
  toolCallId: 'call-1',
  toolName: 'get_kline',
  toolArgsJson: '{"code":"600519"}',
}

function mountCard(props: CardProps = cardProps) {
  // useMessage() 需要 NMessageProvider 祖先——用 render 函数包装，避免模板编译器依赖
  const Host = defineComponent({
    setup() {
      return () => h(NMessageProvider, null, { default: () => h(NApprovalCard, props as any) })
    },
  })
  return mount(Host, { attachTo: document.body })
}

function findButton(wrapper: ReturnType<typeof mountCard>, text: string) {
  return wrapper.findAll('button').find((b) => b.text().includes(text))
}

describe('NApprovalCard', () => {
  beforeEach(() => {
    vi.stubGlobal('fetch', vi.fn())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    document.body.innerHTML = ''
  })

  it('渲染工具名与参数', () => {
    const wrapper = mountCard()
    expect(wrapper.text()).toContain('工具调用待批准')
    expect(wrapper.text()).toContain('get_kline')
    expect(wrapper.text()).toContain('600519')
  })

  it('批准 → POST decision=allow 并 emit responded', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({ ok: true, resumed: true }))
    const wrapper = mountCard()

    const approve = findButton(wrapper, '批准')
    expect(approve).toBeTruthy()
    await approve!.trigger('click')
    await flushPromises()

    expect(fetch).toHaveBeenCalledWith('/api/chat/hitl/respond', expect.objectContaining({
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
    }))
    const init = vi.mocked(fetch).mock.calls[0][1] as RequestInit
    expect(JSON.parse(init.body as string)).toEqual({
      toolCallId: 'call-1', decision: 'approve', sessionId: 's1',
    })

    expect(wrapper.text()).toContain('已批准，执行中…')
    const card = wrapper.findComponent(NApprovalCard)
    expect(card.emitted('responded')?.[0]?.[0]).toEqual({ ok: true, resumed: true })
  })

  it('拒绝 → POST decision=deny', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({ ok: true }))
    const wrapper = mountCard()

    const deny = findButton(wrapper, '拒绝')
    expect(deny).toBeTruthy()
    await deny!.trigger('click')
    await flushPromises()

    const init = vi.mocked(fetch).mock.calls[0][1] as RequestInit
    expect(JSON.parse(init.body as string).decision).toBe('reject')
    expect(wrapper.text()).toContain('已拒绝')
  })

  it('批卡片逐张决策：中间响应不发 responded，最后一张才发', async () => {
    vi.mocked(fetch)
      .mockResolvedValueOnce(okResponse({
        type: 'APPROVAL_REQUEST',
        sessionId: 's1',
        cards: [{ callId: 'call-2', toolName: 'memory_write', title: '写入记忆', summary: 'k=v2' }],
      }))
      .mockResolvedValueOnce(okResponse({ type: 'TEXT', text: '完成' }))
    const wrapper = mountCard({
      sessionId: 's1',
      cards: [
        { callId: 'call-1', toolName: 'memory_write', title: '写入记忆', summary: 'k=v' },
        { callId: 'call-2', toolName: 'memory_write', title: '写入记忆', summary: 'k=v' },
      ],
    })

    expect(wrapper.text()).toContain('第 1 / 2 张')
    await findButton(wrapper, '批准')!.trigger('click')
    await flushPromises()
    const card = wrapper.findComponent(NApprovalCard)
    expect(card.emitted('responded')).toBeUndefined()
    expect(wrapper.text()).toContain('k=v2')

    await findButton(wrapper, '批准')!.trigger('click')
    await flushPromises()
    expect(card.emitted('responded')?.[0]?.[0]).toEqual({ type: 'TEXT', text: '完成' })
  })

  it('批准并记住 → POST remember=true；高风险卡不显示该按钮', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({ type: 'TEXT', text: 'ok' }))
    const wrapper = mountCard()
    await findButton(wrapper, '记住')!.trigger('click')
    await flushPromises()
    const init = vi.mocked(fetch).mock.calls[0][1] as RequestInit
    expect(JSON.parse(init.body as string)).toEqual({
      toolCallId: 'call-1', decision: 'approve', sessionId: 's1', remember: true,
    })

    const highRisk = mountCard({
      sessionId: 's1',
      cards: [{ callId: 'call-9', toolName: 'backfill_data', title: '回补', alwaysAsk: true }],
    })
    expect(findButton(highRisk, '记住')).toBeUndefined()
    expect(highRisk.text()).toContain('高风险操作')
  })

  it('修改参数后批准 → POST modifiedArgs', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({ type: 'TEXT', text: 'ok' }))
    const wrapper = mountCard()

    await findButton(wrapper, '修改参数')!.trigger('click')
    const textarea = wrapper.find('textarea')
    expect(textarea.exists()).toBe(true)
    await textarea.setValue('{"code":"000001","k":"v"}')
    await findButton(wrapper, '保存修改')!.trigger('click')
    expect(wrapper.text()).toContain('已修改 2 个参数')

    await findButton(wrapper, '批准')!.trigger('click')
    await flushPromises()

    const init = vi.mocked(fetch).mock.calls[0][1] as RequestInit
    expect(JSON.parse(init.body as string)).toEqual({
      toolCallId: 'call-1',
      decision: 'approve',
      sessionId: 's1',
      modifiedArgs: { code: '000001', k: 'v' },
    })
  })

  it('非法参数 JSON 不提交，取消后可按原参数批准', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({ type: 'TEXT', text: 'ok' }))
    const wrapper = mountCard()

    await findButton(wrapper, '修改参数')!.trigger('click')
    await wrapper.find('textarea').setValue('not-json')
    await findButton(wrapper, '保存修改')!.trigger('click')
    expect(wrapper.text()).toContain('JSON')
    expect(fetch).not.toHaveBeenCalled()

    await findButton(wrapper, '取消')!.trigger('click')
    await findButton(wrapper, '批准')!.trigger('click')
    await flushPromises()
    const init = vi.mocked(fetch).mock.calls[0][1] as RequestInit
    const body = JSON.parse(init.body as string)
    expect(body.modifiedArgs).toBeUndefined()
  })

  it('请求失败时恢复按钮、不 emit', async () => {
    vi.mocked(fetch).mockResolvedValue({ ok: false, status: 500 } as unknown as Response)
    const wrapper = mountCard()

    await findButton(wrapper, '批准')!.trigger('click')
    await flushPromises()

    expect(findButton(wrapper, '批准')).toBeTruthy()
    expect(wrapper.findComponent(NApprovalCard).emitted('responded')).toBeUndefined()
  })
})
