import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { existsSync, readFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { join } from 'node:path'

// 后端随机端口发现：runtime/http.port → 8080 兜底（与 CLI CliSupport 同策略）
function backendTarget(): string {
  try {
    const f = join(homedir(), '.free-harness', 'runtime', 'http.port')
    if (existsSync(f)) {
      const port = readFileSync(f, 'utf8').trim()
      if (port) return `http://localhost:${port}`
    }
  } catch { /* backend not started — fall through */ }
  return 'http://localhost:8080'
}

export default defineConfig({
  plugins: [vue()],
  server: {
    port: 3000,
    proxy: { '/api': backendTarget() },
    warmup: { clientFiles: ['./src/main.ts', './src/App.vue', './src/stores/market.ts'] },
  },
  optimizeDeps: {
    include: ['vue', 'pinia', 'naive-ui', 'lightweight-charts'],
  },
  build: {
    rollupOptions: {
      output: {
        manualChunks(id: string) {
          if (id.includes('node_modules/naive-ui')) return 'naive-ui'
          if (id.includes('node_modules/lightweight-charts')) return 'lightweight-charts'
          if (id.includes('node_modules/vue') || id.includes('node_modules/pinia')) return 'vue-vendor'
        },
      },
    },
    chunkSizeWarningLimit: 600,
  },
})
