import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { apiDelete, apiGet, apiPost } from './client'

const okResponse = (body: unknown) => ({
  ok: true,
  status: 200,
  json: () => Promise.resolve(body),
}) as unknown as Response

const errorResponse = (status: number, body: unknown) => ({
  ok: false,
  status,
  json: () => Promise.resolve(body),
}) as unknown as Response

describe('api client', () => {
  beforeEach(() => {
    vi.stubGlobal('fetch', vi.fn())
  })

  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('成功时返回解析后的 JSON', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({ a: 1 }))
    await expect(apiGet('/api/x')).resolves.toEqual({ a: 1 })
  })

  it('非 2xx 抛后端 error 字段', async () => {
    vi.mocked(fetch).mockResolvedValue(errorResponse(400, { error: 'path required' }))
    await expect(apiGet('/api/x')).rejects.toThrow('path required')
  })

  it('错误体不是 JSON 时回退到 HTTP 状态码', async () => {
    vi.mocked(fetch).mockResolvedValue({
      ok: false,
      status: 500,
      json: () => Promise.reject(new Error('not json')),
    } as unknown as Response)
    await expect(apiGet('/api/x')).rejects.toThrow('HTTP 500')
  })

  it('POST 发送 JSON body 与 Content-Type', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({}))
    await apiPost('/api/x', { a: 1 })
    expect(fetch).toHaveBeenCalledWith('/api/x', expect.objectContaining({
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ a: 1 }),
    }))
  })

  it('DELETE 使用 DELETE 方法', async () => {
    vi.mocked(fetch).mockResolvedValue(okResponse({}))
    await apiDelete('/api/x')
    expect(fetch).toHaveBeenCalledWith('/api/x', { method: 'DELETE' })
  })
})
