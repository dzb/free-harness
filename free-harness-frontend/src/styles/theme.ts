import type { GlobalThemeOverrides } from 'naive-ui'

/**
 * 全局设计令牌 — 深/浅两套，Naive 组件与自定义 CSS 共用同一组语义色。
 *
 * 方向：中性冷灰底 + 单一蓝紫强调色；涨跌仍遵循 A 股红涨绿跌。
 * 层级只靠 surface 1/2/3 + 1px 边框，不靠粗黑边框或大面积高饱和色。
 */
/** 可切换的强调色（暗/亮各一套，CSS 变量与 Naive 主题共用）。 */
export type AccentId = 'blue' | 'teal' | 'violet' | 'amber'

export const ACCENTS: Record<AccentId, {
  label: string
  dark: string
  darkSoft: string
  light: string
  lightSoft: string
}> = {
  blue: { label: '蓝', dark: '#5b8cff', darkSoft: 'rgba(91, 140, 255, 0.14)',
    light: '#2f6bff', lightSoft: 'rgba(47, 107, 255, 0.10)' },
  teal: { label: '青', dark: '#2dd4bf', darkSoft: 'rgba(45, 212, 191, 0.14)',
    light: '#0d9488', lightSoft: 'rgba(13, 148, 136, 0.10)' },
  violet: { label: '紫', dark: '#a78bfa', darkSoft: 'rgba(167, 139, 250, 0.14)',
    light: '#7c3aed', lightSoft: 'rgba(124, 58, 237, 0.10)' },
  amber: { label: '琥珀', dark: '#f0b45a', darkSoft: 'rgba(240, 180, 90, 0.14)',
    light: '#b45309', lightSoft: 'rgba(180, 83, 9, 0.10)' },
}

export const tokens = {
  dark: {
    bg: '#0b0f15',
    surface: '#121823',
    surface2: '#171f2c',
    surface3: '#1d2736',
    border: '#263141',
    borderStrong: '#334258',
    text: '#e8edf5',
    text2: '#9aa7ba',
    text3: '#6b7a8f',
    accent: '#5b8cff',
    accentSoft: 'rgba(91, 140, 255, 0.14)',
    success: '#23b26d',
    danger: '#ef5b5b',
    warning: '#e0a458',
    shadow: '0 1px 2px rgba(0,0,0,.35), 0 10px 30px rgba(0,0,0,.18)',
  },
  light: {
    bg: '#f4f6f9',
    surface: '#ffffff',
    surface2: '#f7f9fc',
    surface3: '#eef2f8',
    border: '#e2e8f0',
    borderStrong: '#cbd5e1',
    text: '#1b2432',
    text2: '#5b6778',
    text3: '#8b97a8',
    accent: '#2f6bff',
    accentSoft: 'rgba(47, 107, 255, 0.10)',
    success: '#12945a',
    danger: '#d64545',
    warning: '#b7791f',
    shadow: '0 1px 2px rgba(16,24,40,.04), 0 8px 24px rgba(16,24,40,.06)',
  },
}

const fontFamily =
  'Inter, "SF Pro Text", "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", system-ui, sans-serif'

function common(t: typeof tokens.dark): GlobalThemeOverrides['common'] {
  return {
    primaryColor: t.accent,
    primaryColorHover: t.accent,
    primaryColorPressed: t.accent,
    primaryColorSuppl: t.accent,
    infoColor: t.accent,
    successColor: t.success,
    warningColor: t.warning,
    errorColor: t.danger,
    bodyColor: t.bg,
    cardColor: t.surface,
    modalColor: t.surface,
    popoverColor: t.surface2,
    tableColor: t.surface,
    inputColor: t.bg,
    actionColor: t.surface2,
    textColorBase: t.text,
    textColor1: t.text,
    textColor2: t.text2,
    textColor3: t.text3,
    borderColor: t.border,
    dividerColor: t.border,
    borderRadius: '8px',
    borderRadiusSmall: '6px',
    fontSize: '13px',
    fontSizeSmall: '12px',
    fontSizeMedium: '13px',
    fontSizeLarge: '15px',
    fontFamily,
  }
}

export const darkOverrides: GlobalThemeOverrides = {
  common: common(tokens.dark),
  Card: {
    color: tokens.dark.surface,
    borderColor: tokens.dark.border,
    borderRadius: '12px',
    paddingMedium: '16px 18px',
    titleFontSize: '14px',
    titleFontWeight: '600',
  },
  Button: {
    borderRadiusSmall: '7px',
    borderRadiusMedium: '8px',
    heightSmall: '30px',
    fontWeight: '500',
  },
  Input: {
    borderRadius: '8px',
    color: tokens.dark.bg,
    colorFocus: tokens.dark.bg,
    border: `1px solid ${tokens.dark.border}`,
    borderHover: `1px solid ${tokens.dark.borderStrong}`,
    borderFocus: `1px solid ${tokens.dark.accent}`,
  },
  Layout: {
    color: tokens.dark.bg,
    headerColor: tokens.dark.surface,
    headerBorderColor: tokens.dark.border,
  },
  DataTable: {
    thColor: tokens.dark.surface2,
    tdColor: tokens.dark.surface,
    thTextColor: tokens.dark.text3,
    tdTextColor: tokens.dark.text2,
    borderColor: tokens.dark.border,
    thFontWeight: '500',
    rowHoverColor: tokens.dark.surface2,
  },
  Tag: {
    borderRadius: '6px',
  },
}

export const lightOverrides: GlobalThemeOverrides = {
  common: common(tokens.light),
  Card: {
    color: tokens.light.surface,
    borderColor: tokens.light.border,
    borderRadius: '12px',
    paddingMedium: '16px 18px',
    titleFontSize: '14px',
    titleFontWeight: '600',
  },
  Button: {
    borderRadiusSmall: '7px',
    borderRadiusMedium: '8px',
    heightSmall: '30px',
    fontWeight: '500',
  },
  Input: {
    borderRadius: '8px',
    color: tokens.light.surface,
    colorFocus: tokens.light.surface,
    border: `1px solid ${tokens.light.border}`,
    borderHover: `1px solid ${tokens.light.borderStrong}`,
    borderFocus: `1px solid ${tokens.light.accent}`,
  },
  Layout: {
    color: tokens.light.bg,
    headerColor: tokens.light.surface,
    headerBorderColor: tokens.light.border,
  },
  DataTable: {
    thColor: tokens.light.surface2,
    tdColor: tokens.light.surface,
    thTextColor: tokens.light.text3,
    tdTextColor: tokens.light.text2,
    borderColor: tokens.light.border,
    thFontWeight: '500',
    rowHoverColor: tokens.light.surface2,
  },
  Tag: {
    borderRadius: '6px',
  },
}


/**
 * 按明暗 + 强调色生成 Naive 主题覆盖：底/边框/文字沿用基础主题，只替换
 * primary/info 与输入焦点色。CSS 侧由 uiStore.accentCssVars 同步 --accent。
 */
export function accentOverrides(light: boolean, accent: AccentId): GlobalThemeOverrides {
  const base = light ? lightOverrides : darkOverrides
  const a = ACCENTS[accent] || ACCENTS.blue
  const color = light ? a.light : a.dark
  return {
    ...base,
    common: {
      ...(base.common || {}),
      primaryColor: color,
      primaryColorHover: color,
      primaryColorPressed: color,
      primaryColorSuppl: color,
      infoColor: color,
    },
    Input: {
      ...(base.Input || {}),
      borderFocus: `1px solid ${color}`,
    },
  }
}
