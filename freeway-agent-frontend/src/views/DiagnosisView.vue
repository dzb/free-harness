<template>
  <div class="diag-view">
    <NButton text size="small" type="primary" @click="goHome" style="margin-bottom:8px">← 返回首页</NButton>

    <template v-if="diagStore.diagLoading || diagStore.diagnosis">
      <NCard v-if="diagStore.diagLoading || showDiag" size="small" class="card-diagnosis">
        <template #header>
          <div style="display:flex;align-items:center;gap:12px">
            <span style="font-weight:600">AI 诊股进度</span>
            <span v-if="diagStore.diagLoading" style="font-size:13px;color:#f0a020;font-weight:700">{{ diagStore.diagProgress }}%</span>
            <span v-else style="font-size:13px;color:#18a058;font-weight:700">完成 ✓</span>
            <span v-if="diagStore.diagLoading" style="margin-left:auto;font-size:11px;color:#555">{{ diagStore.diagLabel }}</span>
            <NButton v-if="!diagStore.diagLoading" text size="tiny" type="primary" style="margin-left:auto"
              @click="showDiag = !showDiag">{{ showDiag ? '← 收起进度' : '← 展开进度' }}</NButton>
          </div>
        </template>
        <div class="progress-timeline" >
          <template v-for="(group, gi) in stageGroups" :key="'g'+gi">
            <div class="phase-group">
              <div class="phase-label">{{ group.label }} <span style="color:#666">{{ group.doneCount }}/{{ group.stages.length }}</span></div>
              <div v-if="group.type==='parallel'" class="phase-analysts">
                <span v-for="s in group.stages" :key="s?.label" class="analyst-badge"
                  :class="{ done: s.status==='done', active: s.status==='start', error: s.status==='error' }"
                  :title="s.summary || s.label">
                  <span class="analyst-dot"></span>{{ s.label }}
                  <span v-if="s.sentiment==='bullish'" style="color:#ef5350">↑</span>
                  <span v-else-if="s.sentiment==='bearish'" style="color:#26a69a">↓</span>
                </span>
              </div>
              <div v-else class="phase-nodes">
                <div v-for="s in group.stages" :key="s?.label" class="phase-node"
                  :class="{ done: s.status==='done', active: s.status==='start', error: s.status==='error' }">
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
            <NButton text size="tiny" type="primary" @click="clearAndGoHome">← 返回</NButton>
          </div>
        </template>
        <p style="margin:8px 0">{{ diagStore.diagnosis.error }}</p>
        <p style="color:#888;font-size:13px">{{ diagStore.diagnosis.help }}</p>
      </NCard>

      <NCard v-if="diagStore.diagnosis && !diagStore.diagnosis.error && !diagStore.diagLoading" size="small" class="card-diagnosis">
        <template #header>
          <div class="diag-header">
            <NTag :bordered="false" size="small" :type="mktTagType">{{ mktLabel }}</NTag>
            <span class="diag-title">{{ diagStore.diagnosis.tickerName }}({{ diagStore.diagnosis.ticker }}) 诊股报告</span>
            <NButton v-if="!showDiag" text size="tiny" type="primary" @click="showDiag = true">← 展开进度</NButton>
            <NButton text size="tiny" type="primary" @click="downloadMd" class="no-print">下载报告</NButton>
          </div>
        </template>
        <div class="diag-decision">
          <div class="dbox" :class="diagStore.diagnosis.decision">
            <div class="dl">{{ decisionLabel(diagStore.diagnosis.decision) }}</div>
            <div class="dc">置信度 {{ diagStore.diagnosis.confidence }}%</div>
            <div v-if="diagStore.diagnosis.position>0" class="dc" style="color:#a0e0a0">仓位 {{ diagStore.diagnosis.position }}%</div>
          </div>
          <p class="reason">{{ diagStore.diagnosis.reasoning }}</p>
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
            <div class="debate" v-html="formatDebateHtml(diagStore.diagnosis.debateSummary)"></div>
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

    <NCard v-if="!diagStore.diagLoading && !diagStore.diagnosis" size="small" class="card-placeholder">
      <NEmpty description="正在加载诊断，或输入股票代码开始诊断" />
    </NCard>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { NCard, NButton, NTag, NCollapse, NCollapseItem, NEmpty } from 'naive-ui'
import { useDiagnosisStore } from '../stores/diagnosis'
import { useMarketStore } from '../stores/market'

const router = useRouter()
const route = useRoute()
const diagStore = useDiagnosisStore()
const marketStore = useMarketStore()

const showDiag = ref(true)
const expandedNodes = ref(new Set<string>())

const mktLabel = computed(() =>
  marketStore.activeMarket === 'US' ? '美股' : marketStore.activeMarket === 'HK' ? '港股' : 'A股')
const mktTagType = computed(() =>
  marketStore.activeMarket === 'US' ? 'info' : marketStore.activeMarket === 'HK' ? 'success' : 'warning')

const STAGE_ORDER: Record<string, number> = {
  '数据采集': 1,
  '技术分析': 2, '基本面分析': 3, '情绪分析': 4, '新闻分析': 5, '政策分析': 6, '解禁监控': 7, '游资追踪': 8,
  '数据质量门控': 9, '关键假设评估': 10, '研报综合': 11, '催化事件探测': 12,
  '多方辩论 R1': 13, '空方辩论 R1': 14, '多方辩论 R2': 15, '空方辩论 R2': 16, '多方辩论 R3': 17, '空方辩论 R3': 18,
  '中立方辩论裁判': 19, '观察员': 20,
  '投资计划': 21, '交易方案': 22,
  '激进风险 R1': 23, '保守风险 R1': 24, '中性风险 R1': 25,
  '激进风险 R2': 26, '保守风险 R2': 27, '中性风险 R2': 28,
  '最终决策': 29,
}

const stageGroups = computed(() => {
  const all = diagStore.diagStages
  if (!all.length) return []

  function orderOf(s: any) { return STAGE_ORDER[s.label] || 99 }
  function makeGroup(label: string, type: string, items: any[]) {
    items.sort((a, b) => orderOf(a) - orderOf(b))
    const doneCount = items.filter((s: any) => s.status === 'done').length
    return { label, type, stages: items, doneCount }
  }

  const collect: any[] = []; const analysts: any[] = []; const quality: any[] = []
  const assumptions: any[] = []; const manager: any[] = []; const catalyst: any[] = []
  const debate: any[] = []; const plan: any[] = []; const trader: any[] = []
  const risk: any[] = []; const neutral: any[] = []; const observer: any[] = []
  const completeness: any[] = []; const pm: any[] = []; const rest: any[] = []

  for (const s of all) {
    const L = s.label || ''
    if (L.includes('采集'))             collect.push(s)
    else if (L.match(/技术|基本面|情绪|新闻|政策|解禁|游资/)) analysts.push(s)
    else if (L.includes('质量'))        quality.push(s)
    else if (L.includes('假设'))        assumptions.push(s)
    else if (L.includes('研报'))        manager.push(s)
    else if (L.includes('催化'))        catalyst.push(s)
    else if (L.match(/多方|空方/))      debate.push(s)
    else if (L.includes('投资计划'))    plan.push(s)
    else if (L.includes('交易方案'))    trader.push(s)
    else if (L.match(/激进|保守|中性/) && L.includes('风险')) risk.push(s)
    else if (L.includes('中立'))        neutral.push(s)
    else if (L.includes('观察'))        observer.push(s)
    else if (L.includes('完整性'))      completeness.push(s)
    else if (L.includes('决策'))        pm.push(s)
    else                                rest.push(s)
  }

  const groups: any[] = []
  if (collect.length)     groups.push(makeGroup('数据采集', 'single', collect))
  if (analysts.length)    groups.push(makeGroup('分析师 (' + analysts.length + ')', 'parallel', analysts))
  if (quality.length)     groups.push(makeGroup('数据质量', 'single', quality))
  if (manager.length)     groups.push(makeGroup('研报综合', 'single', manager))
  if (assumptions.length) groups.push(makeGroup('关键假设', 'single', assumptions))
  if (debate.length)      groups.push(makeGroup('多轮辩论', 'sequence', debate))
  if (neutral.length || observer.length) groups.push(makeGroup(
    '独立评估 (' + (neutral.length + observer.length) + ')', 'parallel', [...neutral, ...observer]))
  if (catalyst.length)    groups.push(makeGroup('催化探测', 'single', catalyst))
  if (plan.length || trader.length) groups.push(makeGroup('投资计划与交易方案', 'single', [...plan, ...trader]))
  if (risk.length)        groups.push(makeGroup('风险辩论', 'sequence', risk))
  if (completeness.length)   groups.push(makeGroup('信息完整性', 'single', completeness))
  if (pm.length)             groups.push(makeGroup('最终决策', 'single', pm))
  if (rest.length)        groups.push(makeGroup('其他', 'sequence', rest))
  return groups
})

function decisionLabel(d: string) {
  return ({ BUY: '买入', OVERWEIGHT: '增持', HOLD: '持有', UNDERWEIGHT: '减持', SELL: '卖出' } as any)[d] || d
}

function roleLabel(role: string) {
  return ({ role_market: '技术', role_fundamentals: '基本', role_sentiment: '情绪', role_news: '新闻', role_policy: '政策', role_lockup: '解禁', role_hot_money: '游资' } as any)[role] || role
}

function formatDebateHtml(text: string) {
  if (!text) return ''
  let s = text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  s = s.replace(/^={3,}\s*(.+?)\s*={3,}/gm, '<div class="debate-hdr">$1</div>')
  s = s.replace(/^(第\d+轮:)/gm, '<div class="debate-round">$1</div>')
  s = s.replace(/^(多方|空方|激进|保守|中性):\s*/gm, '<span class="debate-side">$1</span> ')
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
  lines.push(d.debateSummary)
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

function goHome() { router.push({ name: 'Home' }) }
function clearAndGoHome() { diagStore.diagnosis = null; goHome() }

onMounted(() => {
  const code = route.params.code as string
  const mode = (route.query.mode as string) || 'full'
  const style = (route.query.style as string) || 'value'
  if (code) {
    diagStore.runDiagnosis(code, marketStore.activeMarket, mode, style)
  }
})
</script>

<style scoped>
.diag-view { padding: 8px; }
.card-diagnosis { margin-bottom: 8px; }
.card-placeholder { flex: 1; display: flex; align-items: center; justify-content: center; min-height: 300px; }
.diag-header { display: flex; align-items: center; gap: 8px; }
.diag-title { font-size: 15px; font-weight: 600; flex: 1; }
.diag-decision { display: flex; gap: 16px; align-items: flex-start; margin-bottom: 8px; }
.dbox { padding: 10px 16px; border-radius: 10px; text-align: center; min-width: 80px; flex-shrink: 0; }
.dbox.BUY { background: #ef535018; border: 1px solid #ef535040; }
.dbox.OVERWEIGHT { background: #f0a02018; border: 1px solid #f0a02040; }
.dbox.HOLD { background: #88888818; border: 1px solid #88888840; }
.dbox.UNDERWEIGHT { background: #ff980018; border: 1px solid #ff980040; }
.dbox.SELL { background: #26a69a18; border: 1px solid #26a69a40; }
.dl { font-size: 22px; font-weight: 700; }
.BUY .dl { color: #ef5350; }
.OVERWEIGHT .dl { color: #f0a020; }
.HOLD .dl { color: #888; }
.UNDERWEIGHT .dl { color: #ff9800; }
.SELL .dl { color: #26a69a; }
.dc { font-size: 13px; color: #888; margin-top: 2px; }
.reason { margin: 0; line-height: 1.7; font-size: 14px; color: #bbb; flex: 1; }
.analyst-row { display: flex; align-items: flex-start; gap: 6px; margin-bottom: 12px; }
.analyst-summary { font-size: 14px; line-height: 1.5; color: #bbb; }
.debate { font-size: 14px; white-space: pre-wrap; margin: 0; line-height: 1.6; color: #999; }
.debate .debate-hdr { font-weight: 700; color: #ccc; font-size: 15px; margin: 0 0 4px; padding-bottom: 4px; border-bottom: 1px solid #444; }
.debate .debate-round { font-weight: 600; color: #b8a0e0; font-size: 14px; margin: 2px 0 1px; }
.debate .debate-side { font-weight: 600; color: #8bc4f0; display: inline-block; min-width: 3.2em; }
.debate .debate-line { padding: 0; }
.progress-timeline { display: flex; flex-direction: column; gap: 0; }
.phase-group { border-left: 2px solid #2a2a3e; padding-left: 14px; margin-bottom: 10px; }
.phase-label { font-size: 14px; color: #888; letter-spacing: 1px; margin-bottom: 6px; font-weight: 600; }
.phase-nodes { display: flex; flex-direction: column; gap: 4px; }
.phase-node { display: flex; align-items: center; gap: 8px; font-size: 15px; flex-wrap: wrap; }
.phase-node .node-dot { width: 10px; height: 10px; border-radius: 50%; flex-shrink: 0; border: 2px solid #444; background: transparent; }
.phase-node.done .node-dot { background: #26a69a; border-color: #26a69a; }
.phase-node.active .node-dot { background: #f0a020; border-color: #f0a020; animation: pulse 1s infinite; }
.phase-node .node-label { color: #aaa; }
.phase-node.done .node-label { color: #ccc; }
.phase-node.active .node-label { color: #f0a020; }
.phase-node .node-tag { font-size: 11px; padding: 1px 5px; border-radius: 3px; }
.phase-node .node-tag.up { color: #ef5350; background: #ef535015; }
.phase-node .node-tag.down { color: #26a69a; background: #26a69a15; }
.phase-node .node-summary { font-size: 13px; color: #999; width: 100%; margin-left: 18px; line-height: 1.5; white-space: pre-wrap; cursor: pointer; }
.phase-node .node-summary .expand-toggle { font-size: 11px; color: #2080f0; white-space: nowrap; }
.phase-analysts { display: flex; flex-wrap: wrap; gap: 4px 10px; }
.analyst-badge { display: flex; align-items: center; gap: 4px; font-size: 12px; color: #aaa; padding: 3px 8px; border-radius: 4px; background: #1a1a2e; }
.analyst-badge .analyst-dot { width: 6px; height: 6px; border-radius: 50%; flex-shrink: 0; border: 2px solid #444; background: transparent; }
.analyst-badge.done { color: #888; }
.analyst-badge.done .analyst-dot { background: #26a69a; border-color: #26a69a; }
.analyst-badge.active { color: #f0a020; }
.analyst-badge.active .analyst-dot { background: #f0a020; border-color: #f0a020; animation: pulse 1s infinite; }
.analyst-badge.error { color: #d03050; }
.analyst-badge.error .analyst-dot { background: #d03050; border-color: #d03050; }
@keyframes pulse { 0%,100%{opacity:1} 50%{opacity:0.3} }
</style>
