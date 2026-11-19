import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'

// 前端单测（审计 2026-11-19 R4 · P3-1）。
// jsdom：组件渲染测试需要 DOM；纯逻辑测试在 jsdom 下同样成立。
export default defineConfig({
  plugins: [vue()],
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test-setup.ts'],
    include: ['src/**/*.spec.ts'],
    coverage: {
      provider: 'v8',
      reporter: ['text', 'json-summary'],
      include: [
        'src/utils/**/*.ts',
        'src/api/**/*.ts',
        'src/stores/**/*.ts',
        'src/constants/**/*.ts',
        'src/components/**/*.vue',
      ],
      exclude: ['src/**/*.spec.ts'],
    },
  },
})
