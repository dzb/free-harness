<template>
  <NCard size="small" title="系统信息">
    <NSpace vertical :size="12">
      <div>
        <div class="section-title">构建</div>
        <div v-if="build" class="kv-grid">
          <span>版本</span><b>{{ build.version }}</b>
          <span>分支</span><b>{{ build.branch }}</b>
          <span>提交</span><b class="mono">{{ shortCommit }}</b>
          <span>构建时间</span><b>{{ build.builtAt }}</b>
          <span>Java</span><b>{{ build.javaVersion }}</b>
          <span>工作区</span><b>{{ build.dirty ? '有未提交修改' : '干净' }}</b>
        </div>
        <p v-else class="muted">构建信息不可读</p>
      </div>

      <div>
        <div class="section-title">服务健康</div>
        <div class="inline-row">
          <NTag size="tiny" :type="healthOk ? 'success' : 'error'">
            {{ healthOk ? '健康' : '异常' }}
          </NTag>
          <span class="muted">{{ healthText || '检查中…' }}</span>
          <NButton size="tiny" secondary :loading="loading" @click="load">刷新</NButton>
        </div>
      </div>

      <div>
        <div class="section-title">MCP 外部工具</div>
        <div v-if="mcp" class="inline-row" style="flex-wrap:wrap">
          <NTag size="tiny" :type="mcp.enabled ? 'success' : 'default'">
            {{ mcp.enabled ? '已启用' : '未启用' }}
          </NTag>
          <NTag v-for="s in mcp.servers || []" :key="s.name" size="tiny"
            :type="s.connected ? 'success' : 'warning'">
            {{ s.name }} · {{ s.connected ? s.toolCount + ' tools' : '未连接' }}
          </NTag>
          <span v-if="!mcp.servers?.length" class="muted">未配置 MCP server</span>
        </div>
        <p v-else class="muted">MCP 状态不可读</p>
      </div>

      <div>
        <div class="section-title">数据与调试</div>
        <div class="inline-row" style="flex-wrap:wrap">
          <a class="link" href="/api/routes" target="_blank" rel="noopener">API 路由</a>
          <a class="link" href="/api/tools" target="_blank" rel="noopener">工具目录</a>
          <a class="link" href="/api/metrics" target="_blank" rel="noopener">运行指标</a>
          <a class="link" href="/api/data/stats" target="_blank" rel="noopener">数据统计</a>
        </div>
        <p class="muted">
          配置写入当前生效的 config.toml / config.json；数据目录见 STORAGE.md。
        </p>
      </div>
    </NSpace>
  </NCard>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { NButton, NCard, NSpace, NTag } from 'naive-ui'

interface BuildInfo {
  version: string; commit: string; branch: string; builtAt: string
  dirty: boolean; javaVersion: string
}
interface McpStatus {
  enabled: boolean
  servers: { name: string; enabled: boolean; connected: boolean; toolCount: number }[]
}

const build = ref<BuildInfo | null>(null)
const mcp = ref<McpStatus | null>(null)
const healthOk = ref(false)
const healthText = ref('')
const loading = ref(false)

const shortCommit = computed(() => (build.value?.commit || 'unknown').slice(0, 12))

async function load() {
  loading.value = true
  try {
    const [b, m, h] = await Promise.all([
      fetch('/api/runtime/build-info').catch(() => null),
      fetch('/api/tools/mcp/status').catch(() => null),
      fetch('/healthz').catch(() => null),
    ])
    if (b?.ok) build.value = await b.json()
    if (m?.ok) mcp.value = await m.json()
    if (h) {
      healthOk.value = h.ok
      const text = await h.text().catch(() => '')
      healthText.value = text.trim() || (h.ok ? 'ok' : `HTTP ${h.status}`)
    } else {
      healthOk.value = false
      healthText.value = '无法连接后端'
    }
  } finally { loading.value = false }
}

onMounted(load)
</script>

<style scoped>
.section-title { font-size: 12px; font-weight: 600; color: var(--text-2); margin-bottom: 6px; }
.kv-grid { display: grid; grid-template-columns: 84px 1fr; gap: 4px 10px; font-size: 12px; color: var(--text-3); }
.kv-grid b { color: var(--text); font-weight: 500; }
.mono { font-family: ui-monospace, monospace; }
.inline-row { display: flex; gap: 8px; align-items: center; }
.muted { color: var(--text-3); font-size: 12px; line-height: 1.6; margin: 0; }
.link { color: var(--accent); font-size: 12px; text-decoration: none; }
.link:hover { text-decoration: underline; }
</style>
