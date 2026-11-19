import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { fetchAbilities, invokeTool } from './tools'

const okResponse = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

const errorResponse = (status: number, body: unknown) => ({
  ok: false,
  status,
  statusText: 'Bad Request',
  json: () => Promise.resolve(body),
}) as unknown as Response

describe('tools api', () => {
  beforeEach(() => {
    vi.stubGlobal('fetch', vi.fn())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('把后端 abilityId 映射为前端 id', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({
      abilities: [{ abilityId: 'backtest', title: '回测', tools: [] }],
    }))
    await expect(fetchAbilities()).resolves.toEqual([
      { abilityId: 'backtest', title: '回测', tools: [], id: 'backtest' },
    ])
  })

  it('能力池接口失败时抛错', async () => {
    vi.mocked(fetch).mockResolvedValue({ ok: false, status: 503 } as unknown as Response)
    await expect(fetchAbilities()).rejects.toThrow('加载工具面失败 (503)')
  })

  it('invokeTool 返回解析后的结构', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({
      tool: 't', ability: 'a', result: '{}', elapsedMs: 3,
    }))
    await expect(invokeTool('t', { x: 1 })).resolves.toMatchObject({ tool: 't', elapsedMs: 3 })
    expect(fetch).toHaveBeenCalledWith('/api/tools/invoke', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ tool: 't', args: { x: 1 } }),
    }))
  })

  it('invokeTool 失败时透出后端 error', async () => {
    vi.mocked(fetch).mockResolvedValue(errorResponse(400, { error: 'DENY 规则拦截' }))
    await expect(invokeTool('t')).rejects.toThrow('DENY 规则拦截')
  })
})
