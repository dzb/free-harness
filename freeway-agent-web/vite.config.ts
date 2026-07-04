import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  server: {
    port: 3000,
    proxy: { '/api': 'http://localhost:8080' },
    warmup: { clientFiles: [
      './src/main.ts', './src/App.vue', './src/stores/market.ts',
      './src/components/KLineChart.vue', './src/components/ChatView.vue',
    ]},
    headers: { 'Cache-Control': 'no-store' },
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
