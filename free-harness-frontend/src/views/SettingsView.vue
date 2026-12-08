<template>
  <div class="page page-narrow settings-page">
    <div class="settings-head">
      <div>
        <h1>设置</h1>
        <p class="muted">模型/联网热生效；对话偏好保存在本浏览器；账户按账户隔离。</p>
      </div>
    </div>

    <NTabs type="line" animated>
      <NTabPane name="model" tab="模型与联网">
        <NSpace vertical :size="16">
          <SettingsLlmPanel />
          <SettingsWebPanel />
        </NSpace>
      </NTabPane>

      <NTabPane name="chat" tab="对话与界面">
        <NSpace vertical :size="16">
          <SettingsAppearancePanel />
          <SettingsShortcutsPanel />
          <NCard size="small" title="对话默认值">
            <NSpace vertical :size="14" style="max-width:420px">
              <div>
                <div class="field-label">默认诊股模式</div>
                <NSelect v-model:value="uiStore.defaultDiagMode" :options="diagModeOptions"
                  size="small" @update:value="saveDiagMode" />
              </div>
              <div>
                <div class="field-label">投资风格（新建账户的缺省值）</div>
                <NSelect v-model:value="uiStore.defaultInvestStyle" :options="investStyleOptions"
                  size="small" @update:value="saveStyle" />
              </div>
              <p class="muted">这两个偏好保存在浏览器 localStorage，不影响服务端账户风格。</p>
            </NSpace>
          </NCard>

          <NCard size="small" title="TUI 终端">
            <div class="inline-row">
              <span class="field-label" style="margin:0">工具轨迹默认展开</span>
              <NSwitch v-model:value="traceExpanded" size="small"
                :loading="savingTui" @update:value="saveTui" />
              <span class="muted">仅影响 `free.sh` 终端客户端；Web 对话不受影响。</span>
            </div>
          </NCard>
        </NSpace>
      </NTabPane>

      <NTabPane name="accounts" tab="账户管理">
        <NCard size="small" title="账户管理">
          <div class="inline-row" style="margin-bottom:10px;flex-wrap:wrap">
            <NInput v-model:value="newName" placeholder="账户名称" size="small" style="width:160px" />
            <NSelect v-model:value="newStyle" :options="investStyleOptions" size="small" style="width:150px" />
            <NButton size="small" type="primary" :loading="creating" @click="create">新建账户</NButton>
          </div>
          <NDataTable size="small" :data="accountStore.accounts" :columns="columns" :max-height="360" />
          <p class="muted" style="margin:10px 0 0">
            账户绑定投资风格：诊股/风险辩论/仓位上限均按账户风格执行；自选与持仓按账户隔离。
            点击行切换当前账户；有持仓的账户不能删除。
          </p>
        </NCard>
      </NTabPane>

      <NTabPane name="export" tab="数据导出">
        <SettingsExportPanel />
      </NTabPane>

      <NTabPane name="system" tab="系统">
        <SettingsSystemPanel />
      </NTabPane>
    </NTabs>
  </div>
</template>

<script setup lang="ts">
import { h, onMounted, ref } from 'vue'
import { NButton, NCard, NDataTable, NInput, NSelect, NSpace, NSwitch, NTabPane, NTabs, NTag, useDialog } from 'naive-ui'
import { useUiStore } from '../stores/ui'
import { useAccountStore } from '../stores/account'
import SettingsAppearancePanel from '../components/settings/SettingsAppearancePanel.vue'
import SettingsShortcutsPanel from '../components/settings/SettingsShortcutsPanel.vue'
import SettingsLlmPanel from '../components/settings/SettingsLlmPanel.vue'
import SettingsWebPanel from '../components/settings/SettingsWebPanel.vue'
import SettingsSystemPanel from '../components/settings/SettingsSystemPanel.vue'
import SettingsExportPanel from '../components/settings/SettingsExportPanel.vue'

const uiStore = useUiStore()
const accountStore = useAccountStore()
const dialog = useDialog()

const diagModeOptions = [
  { label: '深度诊股', value: 'full' },
  { label: '快速诊股', value: 'light' },
]
const investStyleOptions = [
  { label: '价值投资', value: 'value' },
  { label: '趋势投资', value: 'momentum' },
  { label: '成长投资(GARP)', value: 'garp' },
  { label: '量化策略', value: 'quant' },
]

function saveDiagMode(v: string) { localStorage.setItem('defaultDiagMode', v) }
function saveStyle(v: string) { localStorage.setItem('defaultInvestStyle', v) }

// ── TUI 偏好 ─────────────────────────────────────────────
const traceExpanded = ref(false)
const savingTui = ref(false)

async function loadTui() {
  try {
    const r = await fetch('/api/settings/tui')
    if (!r.ok) return
    const body = await r.json()
    traceExpanded.value = !!body.traceExpanded
  } catch { /* 不可读时保持默认 */ }
}

async function saveTui(v: boolean) {
  savingTui.value = true
  try {
    const r = await fetch('/api/settings/tui', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ traceExpanded: v }),
    })
    if (!r.ok) {
      traceExpanded.value = !v
      dialog.error({ title: '保存失败', content: await r.text() })
    }
  } catch {
    traceExpanded.value = !v
    dialog.error({ title: '保存失败', content: '无法连接后端' })
  } finally { savingTui.value = false }
}

// ── 账户管理 ─────────────────────────────────────────────
const newName = ref('')
const newStyle = ref('value')
const creating = ref(false)

const columns = [
  {
    title: '', key: 'active', width: 40,
    render: (r: any) => r.id === accountStore.activeId ? h(NTag, { size: 'tiny', type: 'primary' }, () => '当前') : null,
  },
  { title: '名称', key: 'name', width: 140 },
  { title: '风格', key: 'investStyle', width: 100 },
  { title: '现金', key: 'cash', width: 120 },
  { title: '', key: 'del', width: 60, render: (r: any) =>
    r.id === 'default' ? null : h(NButton, {
      size: 'tiny', type: 'error', secondary: true,
      onClick: () => del(r),
    }, () => '删除'),
  },
]

onMounted(() => {
  void accountStore.load()
  void loadTui()
})

async function create() {
  if (!newName.value.trim()) return
  creating.value = true
  try {
    await accountStore.create(newName.value.trim(), newStyle.value)
    newName.value = ''
  } catch (e: any) {
    dialog.error({ title: '创建失败', content: e.message })
  } finally { creating.value = false }
}

function del(r: any) {
  dialog.warning({
    title: '删除账户',
    content: `确定删除账户「${r.name}」？自选与成交将一并删除（有持仓会被拒绝）。`,
    positiveText: '删除',
    negativeText: '取消',
    async onPositiveClick() {
      const res = await accountStore.remove(r.id)
      if (!res.ok) dialog.error({ title: '删除被拒绝', content: res.error })
    },
  })
}
</script>

<style scoped>
.settings-page { padding-top: 18px; }
.settings-head h1 { font-size: 22px; margin: 0 0 4px; letter-spacing: -.01em; }
.muted { color: var(--text-3); font-size: 12px; line-height: 1.6; margin: 0; }
.field-label { font-size: 12px; color: var(--text-3); margin-bottom: 4px; }
.inline-row { display: flex; gap: 8px; align-items: center; }
</style>
