import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useUiStore } from './ui'

type Listener = (e: { matches: boolean }) => void

function fakeMedia(initial: boolean) {
  const listeners: Listener[] = []
  const mql = {
    matches: initial,
    addEventListener: (_: string, cb: Listener) => listeners.push(cb),
    removeEventListener: () => {},
    emit(v: boolean) {
      mql.matches = v
      for (const cb of listeners) cb({ matches: v })
    },
  }
  return mql
}

describe('ui theme store', () => {
  beforeEach(() => {
    localStorage.clear()
    setActivePinia(createPinia())
  })

  it('默认暗色，切换明暗会持久化', () => {
    const ui = useUiStore()
    expect(ui.themeMode).toBe('dark')
    expect(ui.isLight).toBe(false)

    ui.setThemeMode('light')
    expect(ui.isLight).toBe(true)
    expect(localStorage.getItem('fh-theme')).toBe('light')

    ui.setThemeMode('dark')
    expect(ui.isLight).toBe(false)
    expect(localStorage.getItem('fh-theme')).toBe('dark')
  })

  it('强调色切换写入 CSS 变量并持久化', () => {
    const ui = useUiStore()
    ui.setAccent('violet')
    expect(ui.accent).toBe('violet')
    expect(ui.accentCssVars['--accent']).toContain('a78bfa')
    expect(localStorage.getItem('fh-accent')).toBe('violet')

    ui.setThemeMode('light')
    expect(ui.accentCssVars['--accent']).toBe('#7c3aed')
  })

  it('跟随系统会响应 prefers-color-scheme 变化', () => {
    const media = fakeMedia(false)
    vi.stubGlobal('matchMedia', () => media)
    // store 在 setup 时读取 matchMedia，需要重新创建 pinia
    setActivePinia(createPinia())
    const ui = useUiStore()
    ui.setThemeMode('system')
    expect(ui.isLight).toBe(false)
    media.emit(true)
    expect(ui.isLight).toBe(true)
    media.emit(false)
    expect(ui.isLight).toBe(false)
    vi.unstubAllGlobals()
  })

  it('快捷开关只切明暗，不回到 system', () => {
    const media = fakeMedia(false)
    vi.stubGlobal('matchMedia', () => media)
    setActivePinia(createPinia())
    const ui = useUiStore()
    ui.setThemeMode('system')
    ui.toggleTheme()
    expect(ui.themeMode).toBe('light')
    ui.toggleTheme()
    expect(ui.themeMode).toBe('dark')
    vi.unstubAllGlobals()
  })
})
