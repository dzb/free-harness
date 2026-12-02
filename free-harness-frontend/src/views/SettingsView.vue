<template>
  <div class="page page-narrow">
  <NSpace vertical :size="16">
    <NCard size="small" title="设置">
      <NSpace vertical :size="16" style="max-width:480px">
        <div>
          <label style="display:block;font-size:13px;color:var(--text-3);margin-bottom:4px">默认诊股模式</label>
          <NSelect v-model:value="uiStore.defaultDiagMode" :options="diagModeOptions" size="small" @update:value="saveDiagMode" />
        </div>
        <div>
          <label style="display:block;font-size:13px;color:var(--text-3);margin-bottom:4px">投资风格（新建账户的缺省值）</label>
          <NSelect v-model:value="uiStore.defaultInvestStyle" :options="investStyleOptions" size="small" @update:value="saveStyle" />
        </div>
      </NSpace>
    </NCard>

    <NCard size="small" title="账户管理">
      <template #header-extra>
        <NSpace :size="8">
          <NInput v-model:value="newName" placeholder="账户名称" size="small" style="width:140px" />
          <NSelect v-model:value="newStyle" :options="investStyleOptions" size="small" style="width:130px" />
          <NButton size="small" type="primary" :loading="creating" @click="create">新建账户</NButton>
        </NSpace>
      </template>
      <NDataTable size="small" :data="accountStore.accounts" :columns="columns" :max-height="320" />
      <p style="font-size:12px;color:var(--text-3);margin:8px 0 0">
        账户绑定投资风格：诊股/风险辩论/仓位上限均按账户风格执行；自选与持仓按账户隔离。
        点击行切换当前账户。
      </p>
    </NCard>
  </NSpace>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref, h } from 'vue'
import { NCard, NSpace, NSelect, NInput, NButton, NDataTable, NTag, useDialog } from 'naive-ui'
import { useUiStore } from '../stores/ui'
import { useAccountStore } from '../stores/account'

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

onMounted(() => accountStore.load())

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
