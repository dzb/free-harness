import { defineStore } from 'pinia'
import { ref, computed } from 'vue'

/**
 * 多账户 store — 账户是自选/持仓/成交的归属单位，绑定 investStyle。
 * activeAccountId 持久化到 localStorage；所有账户级 API 调用经 qs() 带上 account 参数。
 */
export const useAccountStore = defineStore('account', () => {
  const accounts = ref<{ id: string; name: string; investStyle: string; cash: string; initialCash: string }[]>([])
  const activeId = ref<string>(localStorage.getItem('fh.activeAccount') || 'default')
  const loading = ref(false)

  const active = computed(() =>
    accounts.value.find((a) => a.id === activeId.value)
      || accounts.value.find((a) => a.id === 'default')
      || accounts.value[0]
      || null)

  function persist() {
    localStorage.setItem('fh.activeAccount', activeId.value)
  }

  function setActive(id: string) {
    activeId.value = id
    persist()
  }

  /** 账户查询串片段 — 其他 store 拼 fetch URL 时统一走这里。 */
  function qs(): string {
    return `account=${encodeURIComponent(activeId.value)}`
  }

  async function load() {
    loading.value = true
    try {
      const r = await fetch('/api/accounts')
      const body = await r.json()
      accounts.value = body.accounts || []
      // 激活账户被删除时回落 default
      if (!accounts.value.some((a) => a.id === activeId.value)) {
        activeId.value = 'default'
        persist()
      }
    } catch { /* 后端不可达 — 保持现值 */ }
    finally { loading.value = false }
  }

  async function create(name: string, investStyle: string, initialCash?: string) {
    const r = await fetch('/api/accounts', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name, investStyle, initialCash }),
    })
    if (!r.ok) throw new Error((await r.json().catch(() => ({}))).error || '创建失败')
    await load()
    return r.json()
  }

  async function update(id: string, patch: { name?: string; investStyle?: string }) {
    const r = await fetch(`/api/accounts/${encodeURIComponent(id)}`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(patch),
    })
    if (!r.ok) throw new Error('更新失败')
    await load()
  }

  async function remove(id: string): Promise<{ ok: boolean; error?: string }> {
    const r = await fetch(`/api/accounts/${encodeURIComponent(id)}`, { method: 'DELETE' })
    if (r.status === 409) {
      const body = await r.json().catch(() => ({}))
      return { ok: false, error: body.error || '仍有持仓，先清仓再删' }
    }
    if (!r.ok) return { ok: false, error: '删除失败' }
    if (activeId.value === id) { activeId.value = 'default'; persist() }
    await load()
    return { ok: true }
  }

  return {
    accounts, activeId, active, loading,
    setActive, qs, load, create, update, remove,
  }
})
