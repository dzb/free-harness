import { defineConfig } from 'vitest/config'

// 前端单测（审计 2026-11-19 R4 · P3-1）。
// 环境用 node：被测对象是纯逻辑（诊断视图归一 / SSE 解析 / api 客户端 / store），
// 不渲染 .vue 组件——组件行为测试留给后续用 @vue/test-utils 的一轮。
export default defineConfig({
  test: {
    environment: 'node',
    include: ['src/**/*.spec.ts'],
    coverage: {
      provider: 'v8',
      reporter: ['text', 'json-summary'],
      include: ['src/utils/**/*.ts', 'src/api/**/*.ts', 'src/stores/**/*.ts', 'src/constants/**/*.ts'],
      exclude: ['src/**/*.spec.ts'],
    },
  },
})
