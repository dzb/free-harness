import { describe, expect, it } from 'vitest'
import { STAGE_ORDER, stageOrder } from './diagnosisStages'

describe('diagnosis stage order', () => {
  it('已知 DAG label 按执行顺序映射', () => {
    expect(stageOrder('数据采集')).toBe(1)
    expect(stageOrder('技术面分析')).toBe(2)
    expect(stageOrder('交易方案')).toBe(24)
    expect(stageOrder('最终决策')).toBe(28)
  })

  it('未知 label 排最后', () => {
    expect(stageOrder('不存在的阶段')).toBe(99)
    expect(stageOrder(undefined)).toBe(99)
    expect(stageOrder('')).toBe(99)
  })

  it('顺序值不重复（重复会让两个阶段抢同一位置）', () => {
    const values = Object.values(STAGE_ORDER)
    expect(new Set(values).size).toBe(values.length)
  })

  it('顺序值连续覆盖 1..28（漏号意味着某个阶段被静默丢弃）', () => {
    const values = Object.values(STAGE_ORDER).sort((a, b) => a - b)
    expect(values[0]).toBe(1)
    expect(values[values.length - 1]).toBe(values.length)
  })
})
