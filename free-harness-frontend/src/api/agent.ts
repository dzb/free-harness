/**
 * Agent 工具面 client（前端 agent 化 F1/U1）——按钮 = agent 工具的 UI 投影。
 *
 * invoke：POST /api/tools/invoke {tool, args}
 *   用户显式点击 = 授权（跳过 owner 审批）；PermissionEngine DENY 规则仍拦截。
 *   返回 { tool, ability, result, parsedJson?, elapsedMs }——parsedJson 供图表/表格消费。
 */
export interface InvokeResult {
  tool: string
  ability: string
  result: string
  parsedJson?: Record<string, unknown>
  elapsedMs: number
}

export interface ToolMeta {
  name: string
  description: string
}

export interface AbilityMeta {
  id: string
  title: string
  whenToUse: string
  tools: ToolMeta[]
}

export async function invokeTool(tool: string, args: Record<string, unknown> = {}): Promise<InvokeResult> {
  const r = await fetch('/api/tools/invoke', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ tool, args }),
  })
  if (!r.ok) {
    const err = await r.json().catch(() => ({ error: r.statusText }))
    throw new Error(err.error ?? `invoke ${tool} 失败 (${r.status})`)
  }
  return r.json()
}

export async function fetchAbilities(): Promise<AbilityMeta[]> {
  const r = await fetch('/api/tools')
  if (!r.ok) throw new Error(`加载工具面失败 (${r.status})`)
  const d = await r.json()
  // 后端字段名 abilityId（ToolHandlers.ListTools）→ 前端 id
  return (d.abilities ?? []).map((a: Record<string, unknown>) => ({ ...a, id: a.abilityId }))
}
