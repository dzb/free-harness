import { describe, expect, it } from 'vitest'
import { formatDiagText, normalizeDiagView, parseChatEvent, parseDiagEvent } from './diagnosisFormat'

describe('parseDiagEvent', () => {
  it('非对象返回 null', () => {
    expect(parseDiagEvent(null)).toBeNull()
    expect(parseDiagEvent('running')).toBeNull()
    expect(parseDiagEvent(42)).toBeNull()
  })

  it('字段缺省时给稳定默认值', () => {
    expect(parseDiagEvent({})).toEqual({
      node: '', status: '', label: '', progress: 0, message: '', extra: {},
    })
  })

  it('label 缺失时回退 message', () => {
    expect(parseDiagEvent({ message: '分析中' })!.label).toBe('分析中')
  })

  it('progress 只接受 number', () => {
    expect(parseDiagEvent({ progress: 42 })!.progress).toBe(42)
    expect(parseDiagEvent({ progress: '42' })!.progress).toBe(0)
  })
})

describe('parseChatEvent', () => {
  it('归一 status 并透传未知字段', () => {
    const evt = parseChatEvent({ type: 'delta', text: 'hi' })!
    expect(evt.status).toBe('')
    expect(evt.text).toBe('hi')
    expect((evt as unknown as Record<string, unknown>).type).toBe('delta')
  })

  it('非对象返回 null', () => {
    expect(parseChatEvent(undefined)).toBeNull()
    expect(parseChatEvent('x')).toBeNull()
  })

  it('解析 SAEP 信封并保留 reasonId/兼容旧 status', () => {
    const evt = parseChatEvent({
      event: 'message.delta',
      runId: 'run_1',
      reasonId: 'reason_1',
      payload: { index: 0, delta: '你好' },
      // 旧字段也在同一帧
      status: 'block_delta',
    })!
    expect(evt.status).toBe('block_delta')
    expect(evt.text).toBe('你好')
    expect(evt.index).toBe(0)
    expect(evt.reasonId).toBe('reason_1')
    expect(evt.event).toBe('message.delta')
  })

  it('解析 tool.start / tool.end / run.result', () => {
    const start = parseChatEvent({
      event: 'tool.start',
      runId: 'r',
      payload: { index: 1, callId: 'c1', name: 'get_quote', args: '{}' },
    })!
    expect(start.status).toBe('block_start')
    expect(start.blockType).toBe('tool_use')
    expect(start.tool).toBe('get_quote')

    const end = parseChatEvent({
      event: 'tool.end',
      runId: 'r',
      payload: { index: 2, callId: 'c1', name: 'get_quote', result: 'ok', elapsedMs: 12 },
    })!
    expect(end.blockType).toBe('tool_result')
    expect(end.summary).toBe('ok')
    expect(end.elapsedMs).toBe(12)
    expect(end.isError).toBe(false)

    const failed = parseChatEvent({
      event: 'tool.end',
      runId: 'r',
      payload: { index: 3, callId: 'c2', name: 'web_search', result: 'timeout',
        elapsedMs: 12, isError: true, toolStatus: 'TIMEOUT' },
    })!
    expect(failed.isError).toBe(true)
    expect(failed.toolStatus).toBe('TIMEOUT')

    const result = parseChatEvent({
      event: 'run.result',
      runId: 'r',
      payload: { data: { type: 'TEXT', text: 'done' } },
    })!
    expect(result.status).toBe('result')
    expect(result.data).toEqual({ type: 'TEXT', text: 'done' })
  })
})

describe('normalizeDiagView', () => {
  it('live 形态：ticker 字段 + analystReportsJson', () => {
    const v = normalizeDiagView({
      ticker: '600519',
      tickerName: '贵州茅台',
      date: '2026-11-19',
      decision: 'BUY',
      confidence: '0.7',
      position: '15',
      analystReportsJson: '[{"role":"技术"}]',
      failedNodes: 'a,b',
      degraded: 'true',
      orchestration: 'pm-loop',
    }, 'live')

    expect(v.ticker).toBe('600519')
    expect(v.tickerName).toBe('贵州茅台')
    expect(v.confidence).toBe(0.7)
    expect(v.position).toBe(15)
    expect(v.analystReports).toEqual([{ role: '技术' }])
    expect(v.failedNodes).toEqual(['a', 'b'])
    expect(v.degraded).toBe(true)
    expect(v.orchestration).toBe('pm-loop')
    expect(v.fromHistory).toBe(false)
  })

  it('history 形态：code/name 字段，坏 JSON 降级为空数组', () => {
    const v = normalizeDiagView(
      { code: '000001', name: '平安银行', analystReports: 'not-json' },
      'history',
    )
    expect(v.ticker).toBe('000001')
    expect(v.tickerName).toBe('平安银行')
    expect(v.analystReports).toEqual([])
    expect(v.fromHistory).toBe(true)
  })

  it('空输入给稳定默认值（决策 HOLD / 编排 dag / degraded false）', () => {
    const v = normalizeDiagView({}, 'live')
    expect(v.decision).toBe('HOLD')
    expect(v.confidence).toBe(0)
    expect(v.position).toBe(0)
    expect(v.orchestration).toBe('dag')
    expect(v.degraded).toBe(false)
    expect(v.failedNodes).toEqual([])
  })
})

describe('formatDiagText', () => {
  const base = normalizeDiagView({
    code: '600519',
    decision: 'BUY',
    confidence: 0.72,
    position: 15,
    reasoning: 'x'.repeat(400),
  }, 'history')

  it('渲染标题、决策、置信度与仓位', () => {
    const text = formatDiagText(base)
    expect(text).toContain('【600519 诊断结果】')
    expect(text).toContain('决策：BUY')
    expect(text).toContain('置信度：72%')
    expect(text).toContain('建议仓位：15%')
  })

  it('reasoning 截断到 300 字符', () => {
    const text = formatDiagText(base)
    expect(text).toContain('x'.repeat(300))
    expect(text).not.toContain('x'.repeat(301))
  })

  it('无仓位时不渲染仓位行；置信度 >1 时按原值显示', () => {
    const text = formatDiagText(normalizeDiagView({ confidence: '72', position: '0' }, 'live'))
    expect(text).toContain('置信度：72%')
    expect(text).not.toContain('建议仓位')
  })
})
