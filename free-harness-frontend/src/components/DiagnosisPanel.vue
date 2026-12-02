<template>
  <div class="diag-view">
    <template v-if="diagStore.diagLoading || diagStore.diagnosis">
      <NCard v-if="diagStore.diagLoading || showDiag" size="small" class="card-diagnosis">
        <template #header>
          <div style="display:flex;align-items:center;gap:12px">
            <span style="font-weight:600">AI 诊股进度</span>
            <span v-if="diagStore.diagLoading" style="font-size:13px;color:var(--warning);font-weight:700">{{ diagStore.diagProgress }}%</span>
            <span v-else style="font-size:13px;color:var(--success);font-weight:700">完成 ✓</span>
            <span v-if="diagStore.diagLoading" style="margin-left:auto;font-size:11px;color:var(--text-3)">{{ diagStore.diagLabel }}</span>
            <NButton v-if="!diagStore.diagLoading" text size="tiny" type="primary" style="margin-left:auto"
              @click="showDiag = !showDiag">{{ showDiag ? '← 收起进度' : '← 展开进度' }}</NButton>
          </div>
        </template>
        <div class="progress-timeline" >
          <template v-for="(group, gi) in stageGroups" :key="'g'+gi">
            <div class="phase-group">
              <div class="phase-label">{{ group.label }} <span style="color:var(--text-3)">{{ group.doneCount }}/{{ group.stages.length }}</span></div>
              <div v-if="group.type==='parallel'" class="phase-analysts">
                <span v-for="s in group.stages" :key="s?.label" class="analyst-badge"
                  :class="{ done: s.status==='done', active: s.status==='start', error: s.status==='error', skipped: s.status==='skipped' }"
                  :title="s.summary || s.label">
                  <span class="analyst-dot"></span>{{ s.label }}
                  <span v-if="s.sentiment==='bullish'" style="color:var(--danger)">↑</span>
                  <span v-else-if="s.sentiment==='bearish'" style="color:var(--success)">↓</span>
                </span>
              </div>
              <div v-else class="phase-nodes">
                <div v-for="s in group.stages" :key="s?.label" class="phase-node"
                  :class="{ done: s.status==='done', active: s.status==='start', error: s.status==='error', skipped: s.status==='skipped' }">
                  <span class="node-dot"></span>
                  <span class="node-label">{{ s.label }}</span>
                  <span v-if="s.sentiment==='bullish'" class="node-tag up">看多</span>
                  <span v-else-if="s.sentiment==='bearish'" class="node-tag down">看空</span>
                  <span v-if="s.status==='done' && s.summary" class="node-summary"
                    :class="{expanded: expandedNodes.has(s.label)}">
                    {{ expandedNodes.has(s.label) ? s.summary : (s.summary.length > 120 ? s.summary.slice(0,120)+'…' : s.summary) }}
                    <span v-if="s.summary.length > 120" class="expand-toggle"
                      @click.stop="expandedNodes.has(s.label) ? expandedNodes.delete(s.label) : expandedNodes.add(s.label)">
                      {{ expandedNodes.has(s.label) ? '[收起]' : '[展开]' }}
                    </span>
                  </span>
                </div>
              </div>
            </div>
          </template>
        </div>
      </NCard>

      <NCard v-if="diagStore.diagnosis?.error" size="small" class="card-diagnosis">
        <template #header>
          <div class="diag-header">
            <NTag :bordered="false" size="small" type="error">错误</NTag>
            <span class="diag-title">诊股失败</span>
            <NButton text size="tiny" type="primary" @click="clearDiag">关闭</NButton>
          </div>
        </template>
        <p style="margin:8px 0">{{ diagStore.diagnosis.error }}</p>
        <p style="color:var(--text-3);font-size:13px">{{ diagStore.diagnosis.help }}</p>
      </NCard>

      <NCard v-if="diagStore.diagnosis && !diagStore.diagnosis.error && !diagStore.diagLoading" size="small" class="card-diagnosis">
        <template #header>
          <div class="diag-header">
            <NTag :bordered="false" size="small" :type="mktTagType">{{ mktLabel }}</NTag>
            <NTag v-if="diagStore.diagnosis.degraded" size="small" type="warning" :bordered="false"
              :title="`降级节点: ${(diagStore.diagnosis.failedNodes || []).join(', ')}`">
              部分降级{{ (diagStore.diagnosis.failedNodes || []).length ? '·' + (diagStore.diagnosis.failedNodes || []).length : '' }}
            </NTag>
            <span class="diag-title">{{ diagStore.diagnosis.tickerName }}({{ diagStore.diagnosis.ticker }}) 诊股报告</span>
            <NButton v-if="!showDiag" text size="tiny" type="primary" @click="showDiag = true">← 展开进度</NButton>
            <NButton text size="tiny" type="primary" @click="downloadMd" class="no-print">下载报告</NButton>
            <NButton text size="tiny" type="primary" :loading="exporting" class="no-print"
              :title="'导出完整 HTML 报告（用最近一次诊断结果，不重跑；可浏览器打印/存 PDF）'"
              @click="exportReport">导出报告</NButton>
            <NButton text size="tiny" type="warning" @click="clearDiag">关闭</NButton>
          </div>
        </template>
        <p v-if="reportError" class="report-error no-print">导出报告失败：{{ reportError }}</p>
        <div class="diag-decision">
          <div class="dbox" :class="diagStore.diagnosis.decision">
            <div class="dl">{{ decisionLabel(diagStore.diagnosis.decision) }}</div>
            <div class="dc">置信度 {{ diagStore.diagnosis.confidence }}%</div>
            <div v-if="(diagStore.diagnosis.position || 0) > 0" class="dc" style="color:var(--success)">仓位 {{ diagStore.diagnosis.position }}%</div>
          </div>
          <div>
            <p class="reason">{{ diagStore.diagnosis.reasoning }}</p>
            <p v-if="classifyLine" class="classify">{{ classifyLine }}</p>
          </div>
        </div>
        <!-- 决策的可审计部分: 核心依据 / 分歧裁决 / 失效条件 / 置信度锚点 -->
        <div v-if="decisionDetail.length" class="pm-detail">
          <div v-for="row in decisionDetail" :key="row.label" class="pm-row">
            <span class="pm-label">{{ row.label }}</span>
            <span class="pm-value" :class="{ warn: row.warn }">{{ row.value }}</span>
          </div>
        </div>
        <NCollapse>
          <NCollapseItem title="投资计划与交易方案" name="plan" v-if="diagStore.diagnosis.investmentPlan || diagStore.diagnosis.tradingPlan">
            <div v-if="diagStore.diagnosis.investmentPlan">
              <strong>投资计划</strong>
              <pre class="debate">{{ diagStore.diagnosis.investmentPlan }}</pre>
            </div>
            <div v-if="diagStore.diagnosis.tradingPlan" style="margin-top:12px">
              <strong>交易方案</strong>
              <pre class="debate">{{ diagStore.diagnosis.tradingPlan }}</pre>
            </div>
          </NCollapseItem>
          <NCollapseItem title="风险辩论" name="risk" v-if="diagStore.diagnosis.riskDebateSummary">
            <div class="debate" v-html="formatDebateHtml(diagStore.diagnosis.riskDebateSummary)"></div>
          </NCollapseItem>
          <NCollapseItem title="多轮辩论" name="d">
            <div class="debate" v-html="formatDebateHtml(diagStore.diagnosis.debateSummary || '')"></div>
          </NCollapseItem>
          <NCollapseItem title="分析师报告 (7份)" name="r">
            <div v-for="r in diagStore.diagnosis.analystReports" :key="r.role" class="analyst-row">
              <NTag size="small" :type="r.sentiment==='bullish'?'success':r.sentiment==='bearish'?'error':'warning'">
                {{ roleLabel(r.role) }}</NTag>
              <span class="analyst-summary">{{ r.summary }}</span>
            </div>
          </NCollapseItem>
        </NCollapse>
      </NCard>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { NCard, NButton, NTag, NCollapse, NCollapseItem, useMessage } from 'naive-ui'
import { useDiagnosisStore } from '../stores/diagnosis'
import { stageOrder } from '../constants/diagnosisStages'
import { apiGet } from '../api/client'

const diagStore = useDiagnosisStore()
const message = useMessage()

const showDiag = ref(true)
const expandedNodes = ref(new Set<string>())
/** 导出报告状态：按钮 loading + 失败时卡片内可见的错误行（NMessage 之外的兜底）。 */
const exporting = ref(false)
const reportError = ref('')

const mktLabel = computed(() => 'A股')
const mktTagType = computed<"warning">(() => 'warning')

/** PM 决策的可审计细节 — 无失效条件时高亮告警。 */
const decisionDetail = computed(() => {
  const d = diagStore.diagnosis
  if (!d) return []
  const rows: { label: string; value: string; warn?: boolean }[] = []
  if (d.keyFactor) rows.push({ label: '核心依据', value: d.keyFactor })
  if (d.dissentRuling) rows.push({ label: '分歧裁决', value: d.dissentRuling })
  if (d.invalidation) rows.push({ label: '失效条件', value: d.invalidation })
  else rows.push({ label: '失效条件', value: '未给出 — 该判断不可证伪', warn: true })
  if (d.confidenceBasis) rows.push({ label: '置信度依据', value: d.confidenceBasis })
  return rows
})

/** 行业 / 板块 / 地区 / 概念 — 诊断管线注入的分类元数据。 */
const classifyLine = computed(() => {
  const d = diagStore.diagnosis
  if (!d) return ''
  return [d.industry, d.board, d.area && `地区: ${d.area}`, d.conceptTags && `概念: ${d.conceptTags}`]
    .filter(Boolean).join(' | ')
})

/**
 * 诊断阶段：直接取自 store 的 `diagStages` 元素类型（形状单源，不在这里重复定义）。
 * status/sentiment 在 store 里声明为 string（SSE payload 动态），这里不另造一层联合
 * 类型去硬转——那只会引入与真实数据无关的断言。
 */
type DiagStage = (typeof diagStore.diagStages)[number]

/** 时间线分组：parallel=并排徽章，single=单节点一行，sequence=逐节点列表。 */
interface StageGroup {
  label: string
  type: 'single' | 'parallel' | 'sequence'
  stages: DiagStage[]
  doneCount: number
}

const stageGroups = computed<StageGroup[]>(() => {
  const all = diagStore.diagStages
  if (!all.length) return []
  function makeGroup(label: string, type: StageGroup['type'], items: DiagStage[]): StageGroup {
    items.sort((a, b) => stageOrder(a.label) - stageOrder(b.label))
    const doneCount = items.filter((s) => s.status === 'done').length
    return { label, type, stages: items, doneCount }
  }
  const collect: DiagStage[] = []; const analysts: DiagStage[] = []; const quality: DiagStage[] = []
  const assumptions: DiagStage[] = []; const manager: DiagStage[] = []; const catalyst: DiagStage[] = []
  const debate: DiagStage[] = []; const plan: DiagStage[] = []; const trader: DiagStage[] = []
  const risk: DiagStage[] = []; const neutral: DiagStage[] = []; const observer: DiagStage[] = []
  const completeness: DiagStage[] = []; const pm: DiagStage[] = []; const rest: DiagStage[] = []
  for (const s of all) {
    const L = s.label || ''
    if (L.includes('采集')) collect.push(s)
    else if (L.match(/技术|基本面|情绪|新闻|政策|解禁|游资/)) analysts.push(s)
    else if (L.includes('质量')) quality.push(s)
    else if (L.includes('假设')) assumptions.push(s)
    else if (L.includes('研报')) manager.push(s)
    else if (L.includes('催化')) catalyst.push(s)
    else if (L.match(/多方|空方/)) debate.push(s)
    else if (L.includes('投资计划')) plan.push(s)
    else if (L.includes('交易方案')) trader.push(s)
    else if (L.includes('风险辩论')) risk.push(s)
    else if (L.includes('中立')) neutral.push(s)
    else if (L.includes('观察')) observer.push(s)
    else if (L.includes('完整性')) completeness.push(s)
    else if (L.includes('决策')) pm.push(s)
    else rest.push(s)
  }
  const groups: StageGroup[] = []
  if (collect.length) groups.push(makeGroup('数据采集', 'single', collect))
  if (analysts.length) groups.push(makeGroup('分析师 (' + analysts.length + ')', 'parallel', analysts))
  if (quality.length) groups.push(makeGroup('数据质量', 'single', quality))
  if (manager.length) groups.push(makeGroup('研报综合', 'single', manager))
  if (assumptions.length) groups.push(makeGroup('关键假设', 'single', assumptions))
  if (debate.length) groups.push(makeGroup('多轮辩论', 'sequence', debate))
  if (neutral.length || observer.length) groups.push(makeGroup('独立评估 (' + (neutral.length + observer.length) + ')', 'parallel', [...neutral, ...observer]))
  if (catalyst.length) groups.push(makeGroup('催化探测', 'single', catalyst))
  if (plan.length || trader.length) groups.push(makeGroup('投资计划与交易方案', 'single', [...plan, ...trader]))
  if (risk.length) groups.push(makeGroup('风险辩论', 'sequence', risk))
  if (completeness.length) groups.push(makeGroup('信息完整性', 'single', completeness))
  if (pm.length) groups.push(makeGroup('最终决策', 'single', pm))
  if (rest.length) groups.push(makeGroup('其他', 'sequence', rest))
  return groups
})

/** 决策档位 → 中文（未知档位原样返回）。 */
const DECISION_LABELS: Readonly<Record<string, string>> = {
  BUY: '买入', OVERWEIGHT: '增持', HOLD: '持有', UNDERWEIGHT: '减持', SELL: '卖出',
}
/** 分析师角色 → 中文（未知角色原样返回）。 */
const ROLE_LABELS: Readonly<Record<string, string>> = {
  role_market: '技术', role_fundamentals: '基本', role_sentiment: '情绪',
  role_news: '新闻', role_policy: '政策', role_lockup: '解禁', role_hot_money: '游资',
}
/** 决策档位 → 中文（未知/缺失档位原样返回，空则空串）。 */
function decisionLabel(d?: string) {
  return (d && DECISION_LABELS[d]) || d || ''
}
function roleLabel(role: string) {
  return ROLE_LABELS[role] || role
}
function formatDebateHtml(text: string) {
  if (!text) return ''
  let s = text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  s = s.replace(/^={3,}\s*(.+?)\s*={3,}/gm, '<div class="debate-hdr">$1</div>')
  s = s.replace(/^(第\d+轮:)/gm, '<div class="debate-round">$1</div>')
  s = s.replace(/^(多方|空方|激进|保守|中性)(\([^)]*\))?:\s*/gm, '<span class="debate-side">$1$2</span> ')
  s = s.split('\n').map(line => {
    const t = line.trim()
    if (!t) return null
    if (t.startsWith('<div')) return line
    return '<div class="debate-line">' + line + '</div>'
  }).filter(Boolean).join('\n')
  return s
}
function downloadMd() {
  const d = diagStore.diagnosis
  if (!d) return
  const lines: string[] = []
  lines.push(`# ${d.tickerName} (${d.ticker}) 诊股报告`)
  lines.push(`> 日期: ${d.date} | 决策: **${d.decision}** | 置信度: ${d.confidence}% | 仓位: ${d.position}%`)
  if (d.investmentPlan || d.tradingPlan) {
    lines.push('## 投资计划与交易方案')
    if (d.investmentPlan) { lines.push(d.investmentPlan); lines.push('') }
    if (d.tradingPlan) { lines.push(d.tradingPlan); lines.push('') }
  }
  if (d.riskDebateSummary) { lines.push('## 风险辩论'); lines.push(d.riskDebateSummary); lines.push('') }
  lines.push('## 多轮辩论')
  lines.push(d.debateSummary ?? '')
  for (const r of d.analystReports || []) {
    const s = r.sentiment === 'bullish' ? '🟢' : r.sentiment === 'bearish' ? '🔴' : '🟡'
    lines.push(`- ${s} **${roleLabel(r.role)}**: ${r.summary}`)
  }
  const blob = new Blob([lines.join('\n')], { type: 'text/markdown' })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = `${d.tickerName || d.ticker}_诊股报告_${d.date}.md`
  a.click()
  URL.revokeObjectURL(a.href)
}

/**
 * 导出完整 HTML 报告：`GET /api/analysis/{code}/report` → {html} → Blob → 新标签打开。
 *
 * <p>后端用 ReportGenerator 渲染完整报告（含图表/样式），用户可直接在浏览器打印或存 PDF。
 * 失败（LLM 未配置的 503、节点失败等）必须在界面上可见——apiGet 会把后端 error 字段
 * 带进 Error.message，这里同时走 NMessage 与卡片内的错误行。
 */
async function exportReport() {
  const d = diagStore.diagnosis
  if (!d?.ticker || exporting.value) return
  exporting.value = true
  reportError.value = ''
  try {
    const r = await apiGet<{ html?: string }>(`/api/analysis/${encodeURIComponent(d.ticker)}/report`)
    const html = r?.html
    if (!html) throw new Error('后端未返回报告内容')
    const blob = new Blob([html], { type: 'text/html' })
    const url = URL.createObjectURL(blob)
    const win = window.open(url, '_blank')
    if (!win) {
      // 弹窗被拦截 → 退回下载，保证用户仍能拿到报告
      const a = document.createElement('a')
      a.href = url
      a.download = `${d.tickerName || d.ticker}_诊股报告_${d.date}.html`
      a.click()
    }
    // 新标签需要时间读取 blob，延迟回收
    setTimeout(() => URL.revokeObjectURL(url), 60_000)
  } catch (e) {
    // 非 Error 抛出也保持原行为：有 message 用它，否则 String(e)
    const msg = typeof e === 'object' && e !== null && 'message' in e && e.message
      ? String(e.message)
      : String(e)
    reportError.value = msg
    message.error(`导出报告失败：${msg}`)
  } finally {
    exporting.value = false
  }
}

function clearDiag() {
  diagStore.diagnosis = null
  diagStore.diagStages = []
}
</script>

<style scoped>
.diag-view { padding: 0; }
.card-diagnosis { margin-bottom: 16px; }
.diag-header { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.diag-title { font-size: 14px; font-weight: 600; flex: 1; color: var(--text); }
.diag-decision { display: flex; gap: 18px; align-items: flex-start; margin-bottom: 10px; }
.report-error { margin: 4px 0 8px; font-size: 12px; color: var(--danger); }
.dbox { padding: 12px 16px; border-radius: 12px; text-align: center; min-width: 92px; flex-shrink: 0; }
.dbox.BUY { background: var(--danger-soft); border: 1px solid color-mix(in srgb, var(--danger) 35%, transparent); }
.dbox.OVERWEIGHT { background: var(--warning-soft); border: 1px solid color-mix(in srgb, var(--warning) 35%, transparent); }
.dbox.HOLD { background: var(--surface-3); border: 1px solid var(--border); }
.dbox.UNDERWEIGHT { background: var(--warning-soft); border: 1px solid color-mix(in srgb, var(--warning) 35%, transparent); }
.dbox.SELL { background: var(--success-soft); border: 1px solid color-mix(in srgb, var(--success) 35%, transparent); }
.dl { font-size: 22px; font-weight: 700; letter-spacing: .02em; }
.BUY .dl { color: var(--danger); }
.OVERWEIGHT .dl { color: var(--warning); }
.HOLD .dl { color: var(--text-2); }
.UNDERWEIGHT .dl { color: var(--warning); }
.SELL .dl { color: var(--success); }
.dc { font-size: 11px; color: var(--text-3); margin-top: 3px; }
.reason { margin: 0; line-height: 1.75; font-size: 13px; color: var(--text-2); flex: 1; }
.classify { margin: 6px 0 0; font-size: 12px; color: var(--text-3); }
.pm-detail { margin: 12px 0 6px; border-left: 2px solid var(--border-strong); padding: 4px 12px; background: var(--surface-2); border-radius: 0 8px 8px 0; }
.pm-row { display: flex; gap: 10px; font-size: 12px; line-height: 1.8; }
.pm-label { flex: 0 0 82px; color: var(--text-3); font-weight: 600; }
.pm-value { color: var(--text-2); }
.pm-value.warn { color: var(--warning); }
.analyst-row { display: flex; align-items: flex-start; gap: 8px; margin-bottom: 12px; }
.analyst-summary { font-size: 13px; line-height: 1.6; color: var(--text-2); }
.debate { font-size: 13px; white-space: pre-wrap; margin: 0; line-height: 1.7; color: var(--text-2); }
.debate .debate-hdr { font-weight: 700; color: var(--text); font-size: 14px; margin: 0 0 6px; padding-bottom: 6px; border-bottom: 1px solid var(--border); }
.debate .debate-round { font-weight: 600; color: var(--accent); font-size: 13px; margin: 4px 0 2px; }
.debate .debate-side { font-weight: 600; color: var(--accent); display: inline-block; min-width: 3.2em; }
.debate .debate-line { padding: 0; }
.progress-timeline { display: flex; flex-direction: column; gap: 0; }
.phase-group { border-left: 1px solid var(--border); padding-left: 14px; margin-bottom: 12px; }
.phase-label { font-size: 12px; color: var(--text-3); letter-spacing: .03em; margin-bottom: 8px; font-weight: 600; }
.phase-nodes { display: flex; flex-direction: column; gap: 6px; }
.phase-node { display: flex; align-items: center; gap: 8px; font-size: 13px; flex-wrap: wrap; }
.phase-node .node-dot { width: 8px; height: 8px; border-radius: 50%; flex-shrink: 0; border: 2px solid var(--border-strong); background: transparent; }
.phase-node.done .node-dot { background: var(--success); border-color: var(--success); }
.phase-node.active .node-dot { background: var(--warning); border-color: var(--warning); animation: pulse 1s infinite; }
.phase-node .node-label { color: var(--text-3); }
.phase-node.done .node-label { color: var(--text-2); }
.phase-node.active .node-label { color: var(--warning); }
.phase-node .node-tag { font-size: 10px; padding: 1px 6px; border-radius: 999px; }
.phase-node .node-tag.up { color: var(--danger); background: var(--danger-soft); }
.phase-node .node-tag.down { color: var(--success); background: var(--success-soft); }
.phase-node .node-summary { font-size: 12px; color: var(--text-3); width: 100%; margin-left: 16px; line-height: 1.6; white-space: pre-wrap; cursor: pointer; }
.phase-node .node-summary .expand-toggle { font-size: 11px; color: var(--accent); white-space: nowrap; }
.phase-analysts { display: flex; flex-wrap: wrap; gap: 6px 8px; }
.analyst-badge { display: flex; align-items: center; gap: 5px; font-size: 11px; color: var(--text-3); padding: 4px 8px; border-radius: 7px; background: var(--surface-2); border: 1px solid var(--border); }
.analyst-badge .analyst-dot { width: 6px; height: 6px; border-radius: 50%; flex-shrink: 0; border: 1px solid var(--border-strong); background: transparent; }
.analyst-badge.done { color: var(--text-2); }
.analyst-badge.done .analyst-dot { background: var(--success); border-color: var(--success); }
.analyst-badge.active { color: var(--warning); }
.analyst-badge.active .analyst-dot { background: var(--warning); border-color: var(--warning); animation: pulse 1s infinite; }
.analyst-badge.error { color: var(--danger); }
.analyst-badge.error .analyst-dot { background: var(--danger); border-color: var(--danger); }
.analyst-badge.skipped, .phase-node.skipped { color: var(--text-3); opacity: .55; }
@keyframes pulse { 0%, 100% { opacity: 1; } 50% { opacity: .3; } }
</style>
