import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { defineComponent, h } from 'vue'
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Pinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import type { Router } from 'vue-router'
import ShortcutHost from './ShortcutHost.vue'
import { useUiStore } from '../../stores/ui'

const Dummy = defineComponent({ setup: () => () => h('div', 'page') })

function makeRouter(): Router {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: Dummy },
      { path: '/chat', component: Dummy },
      { path: '/backtest', component: Dummy },
      { path: '/settings', component: Dummy },
    ],
  })
}

function key(key: string, target?: EventTarget, init: KeyboardEventInit = {}) {
  const e = new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, ...init })
  if (target) target.dispatchEvent(e)
  else window.dispatchEvent(e)
}

enableAutoUnmount(afterEach)

describe('ShortcutHost', () => {
  let pinia: Pinia
  let router: Router

  beforeEach(async () => {
    pinia = createPinia()
    setActivePinia(pinia)
    router = makeRouter()
    await router.push('/')
  })

  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('? 打开快捷键帮助', async () => {
    mount(ShortcutHost, { global: { plugins: [pinia, router] } })
    key('?')
    await flushPromises()
    expect(document.body.textContent).toContain('键盘快捷键')
    expect(document.body.textContent).toContain('g c')

    // NModal 关闭有过渡，DOM 文本会暂留；这里只验证打开与快捷键表内容
  })

  it('g c 导航到对话页', async () => {
    mount(ShortcutHost, { global: { plugins: [pinia, router] } })
    key('g')
    key('c')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/chat')
  })

  it('输入框内不触发单键快捷键', async () => {
    mount(ShortcutHost, { global: { plugins: [pinia, router] } })
    const input = document.createElement('input')
    document.body.appendChild(input)
    input.focus()
    const ui = useUiStore()
    const before = ui.isLight
    key('t', input)
    expect(ui.isLight).toBe(before)
    key('?', input)
    await flushPromises()
    expect(document.body.textContent).not.toContain('键盘快捷键')
  })

  it('t 切换主题，⌘K 派发聚焦事件', async () => {
    mount(ShortcutHost, { global: { plugins: [pinia, router] } })
    const ui = useUiStore()
    ui.setThemeMode('dark')
    key('t')
    expect(ui.isLight).toBe(true)

    let focused = 0
    const listener = () => { focused++ }
    window.addEventListener('fh-focus-stock', listener)
    key('k', undefined, { metaKey: true })
    expect(focused).toBe(1)
    window.removeEventListener('fh-focus-stock', listener)

    let searched = 0
    const searchListener = () => { searched++ }
    window.addEventListener('fh-message-search', searchListener)
    key('f', undefined, { metaKey: true, shiftKey: true })
    expect(searched).toBe(1)
    window.removeEventListener('fh-message-search', searchListener)
  })
})
