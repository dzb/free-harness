<template>
  <NCard size="small" title="联网搜索">
    <template #header-extra>
      <NTag size="tiny" :type="enabled ? 'success' : 'default'">
        {{ enabled ? '已开启' : '已关闭' }}
      </NTag>
      <span v-if="searchMasked" class="muted" style="margin-left:8px">
        搜索 Key {{ searchMasked }}
      </span>
    </template>

    <NSpace vertical :size="10" style="max-width:560px">
      <div class="inline-row">
        <span class="field-label" style="margin:0">启用联网研究（web_search / web_fetch / 网页片段入库）</span>
        <NSwitch v-model:value="enabled" size="small" />
      </div>

      <div>
        <div class="field-label">搜索 Key</div>
        <NInput v-model:value="apiKey" type="password" show-password-on="click" size="small"
          :placeholder="searchMasked ? `当前 ${searchMasked}（留空保留）` : 'sk-…（可留空，走 DDG 兜底）'" />
      </div>

      <div>
        <div class="field-label">搜索端点</div>
        <NInput v-model:value="baseUrl" size="small"
          placeholder="默认 https://api.deepseek.com（站根）" />
      </div>

      <div>
        <div class="field-label">后端链（顺序即优先级）</div>
        <NSelect v-model:value="backends" multiple size="small"
          :options="[{ label: 'deepseek', value: 'deepseek' }, { label: 'ddg', value: 'ddg' }]"
          placeholder="deepseek, ddg" />
      </div>

      <div>
        <div class="field-label">权威站点白名单（留空用默认）</div>
        <NDynamicTags v-model:value="domains" size="small" />
        <p class="muted">政策/公告核验时优先这些域名；默认包含 csrc.gov.cn、sse.com.cn 等。</p>
      </div>

      <div class="inline-row">
        <NButton size="small" type="primary" :loading="saving" @click="save">保存</NButton>
        <NButton size="small" secondary :loading="testingSearch" @click="test('search')">测搜索</NButton>
        <NButton size="small" secondary :loading="testingFetch" @click="test('fetch')">测抓取</NButton>
        <span class="muted">搜索测试会产生 1 次计费</span>
      </div>

      <p v-if="error" class="err">{{ error }}</p>
      <p v-if="message" class="ok">{{ message }}</p>
      <p v-if="testResult" class="muted">{{ testResult }}</p>
    </NSpace>
  </NCard>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NButton, NCard, NDynamicTags, NInput, NSelect, NSpace, NSwitch, NTag } from 'naive-ui'

const enabled = ref(false)
const searchMasked = ref<string | null>(null)
const apiKey = ref('')
const baseUrl = ref('')
const backends = ref<string[]>(['deepseek', 'ddg'])
const domains = ref<string[]>([])
const saving = ref(false)
const testingSearch = ref(false)
const testingFetch = ref(false)
const error = ref('')
const message = ref('')
const testResult = ref('')

async function load() {
  try {
    const [setupRes, webRes] = await Promise.all([
      fetch('/api/setup'),
      fetch('/api/settings/web'),
    ])
    if (setupRes.ok) {
      const s = await setupRes.json()
      searchMasked.value = s.search?.masked || null
      baseUrl.value = s.search?.baseUrl || ''
      if (Array.isArray(s.search?.backends) && s.search.backends.length) {
        backends.value = s.search.backends
      }
    }
    if (webRes.ok) {
      const w = await webRes.json()
      enabled.value = !!w.enabled
      if (Array.isArray(w.authoritativeDomains)) domains.value = w.authoritativeDomains
      if (Array.isArray(w.backends) && w.backends.length) backends.value = w.backends
    }
  } catch { /* 保持默认表单 */ }
}

async function save() {
  error.value = ''
  message.value = ''
  testResult.value = ''
  saving.value = true
  try {
    const r = await fetch('/api/settings/web', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        apiKey: apiKey.value.trim() || undefined,
        baseUrl: baseUrl.value.trim() || undefined,
        backends: backends.value.join(','),
        enabled: enabled.value,
        authoritativeDomains: domains.value,
      }),
    })
    const body = await r.json().catch(() => ({}))
    if (!r.ok) throw new Error(body.error || `HTTP ${r.status}`)
    apiKey.value = ''
    message.value = '联网设置已保存并热生效'
    await load()
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally { saving.value = false }
}

async function test(target: 'search' | 'fetch') {
  error.value = ''
  testResult.value = ''
  if (target === 'search') testingSearch.value = true
  else testingFetch.value = true
  try {
    const r = await fetch('/api/setup/test', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ target }),
    })
    const body = await r.json().catch(() => ({}))
    testResult.value = body.ok
      ? `✓ ${body.detail || target + ' 正常'} · ${body.latencyMs ?? 0}ms`
      : `✗ ${body.detail || target + ' 失败'}`
  } catch {
    testResult.value = '✗ 测试请求失败'
  } finally {
    testingSearch.value = false
    testingFetch.value = false
  }
}

onMounted(load)
</script>

<style scoped>
.field-label { font-size: 12px; color: var(--text-3); margin-bottom: 4px; }
.inline-row { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
.muted { color: var(--text-3); font-size: 12px; line-height: 1.6; margin: 0; }
.err { color: var(--danger); font-size: 12px; margin: 0; }
.ok { color: var(--success); font-size: 12px; margin: 0; }
</style>
