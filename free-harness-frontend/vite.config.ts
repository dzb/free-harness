import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { existsSync, readFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { join } from 'node:path'

// 后端随机端口发现 — 每请求重读 runtime/http.port：后端重启换端口后
// 旧实现仍指向启动瞬间的端口，整站 /api 静默 ECONNREFUSED（审计 E1）
function backendPort(): number | null {
  try {
    const f = join(homedir(), '.free-harness', 'runtime', 'http.port')
    if (!existsSync(f)) return null
    const p = parseInt(readFileSync(f, 'utf8').trim(), 10)
    return Number.isInteger(p) && p > 0 && p < 65536 ? p : null
  } catch {
    return null
  }
}
function backendTarget(): string {
  return `http://localhost:${backendPort() ?? 8080}`
}

export default defineConfig({
  plugins: [vue()],
  server: {
    port: 3000,
    proxy: {
      '/api': {
        target: backendTarget(),
        // 每次代理时重读端口 — http-proxy 的 target 在 web() 传参处生效
        configure(proxy) {
          type Web = (req: unknown, res: unknown, opts?: Record<string, unknown>) => unknown
          const orig: Web = proxy.web.bind(proxy) as Web
          ;(proxy as unknown as { web: Web }).web = (req, res, opts = {}) =>
            orig(req, res, { ...opts, target: `http://localhost:${backendPort() ?? 8080}` })
          proxy.on('error', (err: Error) => console.log('[api-proxy]', err.message))
        },
      },
    },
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
