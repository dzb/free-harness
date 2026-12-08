<template>
  <NCard size="small" title="外观">
    <NSpace vertical :size="12">
      <div>
        <div class="field-label">主题模式</div>
        <div class="theme-grid">
          <button
            v-for="m in modes"
            :key="m.id"
            type="button"
            class="theme-card"
            :class="{ active: ui.themeMode === m.id }"
            @click="ui.setThemeMode(m.id)"
          >
            <span class="theme-icon">{{ m.icon }}</span>
            <span class="theme-label">{{ m.label }}</span>
            <span class="theme-desc">{{ m.desc }}</span>
          </button>
        </div>
      </div>

      <div>
        <div class="field-label">强调色</div>
        <div class="accent-row">
          <button
            v-for="a in accentList"
            :key="a.id"
            type="button"
            class="accent-dot"
            :class="{ active: ui.accent === a.id }"
            :style="{ background: ui.isLight ? a.light : a.dark }"
            :title="a.label"
            :aria-label="'强调色 ' + a.label"
            @click="ui.setAccent(a.id)"
          />
          <span class="muted">{{ ACCENTS[ui.accent]?.label || '蓝' }}</span>
        </div>
      </div>

      <div class="preview">
        <div class="preview-title">预览</div>
        <div class="preview-row">
          <span class="preview-tag">示例标签</span>
          <button type="button" class="preview-btn">主按钮</button>
          <span class="preview-link">链接/强调文字</span>
        </div>
        <div class="preview-card">
          <b>卡片标题</b>
          <span class="muted">正文使用 --text-2；边框与表面层级随明暗切换。</span>
        </div>
      </div>

      <p class="muted">
        主题与强调色保存在本浏览器 localStorage（fh-theme / fh-accent）；
        跟随系统会监听 prefers-color-scheme。TUI 主题是独立设置。
      </p>
    </NSpace>
  </NCard>
</template>

<script setup lang="ts">
import { NCard, NSpace } from 'naive-ui'
import { ACCENTS, type AccentId } from '../../styles/theme'
import { useUiStore, type ThemeMode } from '../../stores/ui'

const ui = useUiStore()
const accentList = (Object.keys(ACCENTS) as AccentId[]).map(id => ({ id, ...ACCENTS[id] }))
const modes: { id: ThemeMode; label: string; icon: string; desc: string }[] = [
  { id: 'dark', label: '暗色', icon: '☾', desc: '默认深色界面' },
  { id: 'light', label: '亮色', icon: '☀', desc: '日间浅色界面' },
  { id: 'system', label: '跟随系统', icon: '🖥', desc: '随系统外观切换' },
]
</script>

<style scoped>
.field-label { font-size: 12px; color: var(--text-3); margin-bottom: 6px; }
.theme-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; }
.theme-card {
  display: flex; flex-direction: column; align-items: flex-start; gap: 2px;
  padding: 10px 12px; border-radius: 10px; cursor: pointer;
  background: var(--surface-2); color: var(--text); border: 1px solid var(--border);
  text-align: left; transition: border-color .15s, background .15s, transform .1s;
}
.theme-card:hover { border-color: var(--border-strong); }
.theme-card.active { border-color: var(--accent); background: var(--accent-soft); }
.theme-icon { font-size: 18px; }
.theme-label { font-size: 13px; font-weight: 600; }
.theme-desc { font-size: 11px; color: var(--text-3); }
.accent-row { display: flex; align-items: center; gap: 10px; }
.accent-dot {
  width: 24px; height: 24px; border-radius: 999px; border: 2px solid transparent;
  cursor: pointer; padding: 0; outline: none;
}
.accent-dot.active { border-color: var(--text); box-shadow: 0 0 0 2px var(--surface-2) inset; }
.preview {
  border: 1px solid var(--border); border-radius: 10px;
  background: var(--surface-2); padding: 12px;
}
.preview-title { font-size: 11px; color: var(--text-3); margin-bottom: 8px; }
.preview-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 10px; }
.preview-tag {
  font-size: 11px; padding: 2px 8px; border-radius: 6px;
  background: var(--accent-soft); color: var(--accent);
}
.preview-btn {
  font-size: 12px; padding: 4px 12px; border-radius: 7px; border: none;
  background: var(--accent); color: #fff; cursor: default;
}
.preview-link { font-size: 12px; color: var(--accent); }
.preview-card {
  display: flex; flex-direction: column; gap: 2px;
  padding: 8px 10px; border-radius: 8px; background: var(--surface);
  border: 1px solid var(--border); font-size: 12px;
}
.muted { color: var(--text-3); font-size: 12px; line-height: 1.6; margin: 0; }
@media (max-width: 520px) {
  .theme-grid { grid-template-columns: 1fr; }
}
</style>
