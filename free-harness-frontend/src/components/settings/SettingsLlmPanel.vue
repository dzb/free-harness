<template>
  <NCard size="small" title="模型服务">
    <template #header-extra>
      <NTag size="tiny" :type="status?.configured ? 'success' : 'warning'">
        {{ status?.configured ? '已配置' : '未配置' }}
      </NTag>
      <span v-if="status?.configured" class="muted" style="margin-left:8px">
        {{ status.providerId || 'custom' }} · {{ status.masked || 'key 已配置' }}
      </span>
    </template>

    <NSpace vertical :size="10" style="max-width:560px">
      <div>
        <div class="field-label">供应商（OpenAI 兼容端点）</div>
        <NSelect
          v-model:value="providerId"
          size="small"
          :options="providers.map(p => ({ label: p.label, value: p.id }))"
          placeholder="选择供应商"
          @update:value="applyProvider"
        />
      </div>

      <div>
        <div class="field-label">网关地址</div>
        <NInput v-model:value="baseUrl" size="small"
          placeholder="默认 https://api.deepseek.com/v1" />
      </div>

      <div>
        <div class="field-label">API Key</div>
        <div class="inline-row">
          <NInput v-model:value="apiKey" type="password" show-password-on="click" size="small"
            :placeholder="status?.masked ? `当前 ${status.masked}（留空保留）` : 'sk-...（本地 Ollama 可留空）'"
            @keyup.enter="save" />
          <NButton size="small" type="primary" :loading="saving" @click="save">保存并测试</NButton>
        </div>
      </div>

      <div>
        <div class="field-label">Fast 模型（分析/工具循环）</div>
        <div class="inline-row">
          <NSelect v-if="modelsReadonly" v-model:value="fastModel" size="small" filterable
            :options="models.map(m => ({ label: m, value: m }))" placeholder="选择 fast 模型" />
          <NInput v-else v-model:value="fastModel" size="small"
            placeholder="fast 模型名（探测失败可手填）" />
          <NButton size="small" secondary :loading="probing" @click="probe">探测模型</NButton>
        </div>
      </div>

      <div>
        <div class="field-label">Deep 模型（DAG 诊断/投资计划）</div>
        <NInput v-model:value="deepModel" size="small"
          placeholder="留空则跟随 fast / 供应商默认" />
      </div>

      <p class="muted">
        保存后立即热生效，写入当前配置文件（config.toml 或 config.json，权限 600）；
        保存后会做一次真实 LLM 连通性校验。
      </p>
      <p v-if="error" class="err">{{ error }}</p>
      <p v-if="message" class="ok">{{ message }}</p>
      <p v-if="testResult" class="muted">{{ testResult }}</p>
    </NSpace>
  </NCard>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { NButton, NCard, NInput, NSelect, NSpace, NTag } from 'naive-ui'

interface Provider { id: string; label: string; baseUrl: string; fastModel: string; deepModel: string; keyOptional?: boolean }
interface LlmStatus {
  configured: boolean
  masked: string | null
  providerId?: string
  baseUrl: string
  fastModel: string
  deepModel: string
}

const providers = ref<Provider[]>([])
const status = ref<LlmStatus | null>(null)
const providerId = ref('')
const apiKey = ref('')
const baseUrl = ref('')
const fastModel = ref('')
const deepModel = ref('')
const models = ref<string[]>([])
const modelsReadonly = ref(false)
const probing = ref(false)
const saving = ref(false)
const error = ref('')
const message = ref('')
const testResult = ref('')

function applyProvider(id: string) {
  const p = providers.value.find(x => x.id === id)
  if (!p) return
  baseUrl.value = p.baseUrl || baseUrl.value
  if (p.fastModel) fastModel.value = p.fastModel
  if (p.deepModel) deepModel.value = p.deepModel
}

async function fetchProviders() {
  try {
    const r = await fetch('/api/setup/providers')
    const body = await r.json()
    providers.value = body.providers || []
  } catch { providers.value = [] }
}

async function fetchStatus() {
  try {
    const r = await fetch('/api/setup')
    if (!r.ok) return
    const body = await r.json()
    status.value = body.llm || null
    if (!providerId.value && body.llm?.providerId) providerId.value = body.llm.providerId
    if (!baseUrl.value) baseUrl.value = body.llm?.baseUrl || ''
    if (!fastModel.value) fastModel.value = body.llm?.fastModel || ''
    if (!deepModel.value) deepModel.value = body.llm?.deepModel || ''
  } catch { /* 状态不可读时保留表单 */ }
}

async function probe() {
  error.value = ''
  probing.value = true
  try {
    const r = await fetch('/api/setup/models', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        baseUrl: baseUrl.value.trim() || undefined,
        apiKey: apiKey.value.trim() || undefined,
      }),
    })
    const body = await r.json().catch(() => ({}))
    models.value = body.models || []
    modelsReadonly.value = models.value.length > 0
    if (models.value.length && !models.value.includes(fastModel.value)) {
      fastModel.value = models.value[0]
      if (!deepModel.value) deepModel.value = models.value[0]
    }
    if (!models.value.length) error.value = '未探测到模型列表，可手填模型名'
  } catch {
    error.value = '模型探测请求失败，可手填模型名'
  } finally { probing.value = false }
}

async function save() {
  error.value = ''
  message.value = ''
  testResult.value = ''
  const p = providers.value.find(x => x.id === providerId.value)
  if (!apiKey.value.trim() && !p?.keyOptional && !status.value?.configured) {
    error.value = '请输入 API Key'
    return
  }
  saving.value = true
  try {
    const r = await fetch('/api/setup/llm', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        apiKey: apiKey.value.trim() || undefined,
        baseUrl: baseUrl.value.trim() || undefined,
        providerId: providerId.value || undefined,
        fastModel: fastModel.value.trim() || undefined,
        deepModel: deepModel.value.trim() || undefined,
      }),
    })
    const body = await r.json().catch(() => ({}))
    if (!r.ok) throw new Error(body.error || `HTTP ${r.status}`)
    apiKey.value = ''
    message.value = '已保存并热生效'
    await fetchStatus()
    const t = await fetch('/api/setup/test', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ target: 'llm' }),
    })
    const tb = await t.json().catch(() => ({}))
    testResult.value = tb.ok
      ? `✓ 连通性校验通过（${tb.latencyMs ?? 0}ms）`
      : `✗ 保存成功，但连通性校验失败：${tb.detail || '未知错误'}`
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally { saving.value = false }
}

onMounted(() => { void fetchProviders(); void fetchStatus() })
</script>

<style scoped>
.field-label { font-size: 12px; color: var(--text-3); margin-bottom: 4px; }
.inline-row { display: flex; gap: 8px; align-items: center; }
.inline-row :deep(.n-input), .inline-row :deep(.n-select) { flex: 1; min-width: 0; }
.muted { color: var(--text-3); font-size: 12px; line-height: 1.6; margin: 0; }
.err { color: var(--danger); font-size: 12px; margin: 0; }
.ok { color: var(--success); font-size: 12px; margin: 0; }
</style>
