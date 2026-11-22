/**
 * 统一 fetch 客户端（轮次 2 审计 #5 / 轮次 6）：此前 ~45 个裸 fetch 调用点
 * 至少 8 种错误处理写法，AgentView 大多数不检查 r.ok——失败响应的 error
 * 字段被当成功数据渲染。
 *
 * 约定：非 2xx → 抛 Error（message 优先取后端 error 字段）；
 * 成功 → 解析后的 JSON。网络异常原样上抛由调用方 catch 展示。
 */
async function request<T>(url: string, init?: RequestInit): Promise<T> {
  const r = await fetch(url, init)
  if (!r.ok) {
    let detail = `HTTP ${r.status}`
    try {
      const body = await r.json()
      if (body?.error) detail = String(body.error)
    } catch { /* 非 JSON 错误体 → 保底 status */ }
    throw new Error(detail)
  }
  return r.json() as Promise<T>
}

export function apiGet<T = unknown>(url: string): Promise<T> {
  return request<T>(url)
}

export function apiPost<T = unknown>(url: string, body?: unknown): Promise<T> {
  return request<T>(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  })
}

export function apiDelete<T = unknown>(url: string): Promise<T> {
  return request<T>(url, { method: 'DELETE' })
}
