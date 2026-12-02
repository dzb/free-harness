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
  toolCallId: string
  toolName: string
  toolArgsJson: string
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
      return () => h(NMessageProvider, null, { default: () => h(NApprovalCard, props) })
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
      toolCallId: 'call-1', decision: 'allow', sessionId: 's1',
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
    expect(JSON.parse(init.body as string).decision).toBe('deny')
    expect(wrapper.text()).toContain('已拒绝')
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
