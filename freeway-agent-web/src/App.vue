<template>
  <NConfigProvider :theme="darkTheme">
    <NLayout class="app">
      <!-- Header -->
      <NLayoutHeader bordered>
        <div class="hdr">
          <div class="hdr-l">
            <h2>Freeway Agent</h2>
            <NTabs type="bar" :value="store.activeMarket" @update:value="(v: any) => store.switchMarket(v)"
              size="small" class="hdr-tabs">
              <NTab name="CN">A股</NTab>
              <NTab name="US">美股</NTab>
              <NTab name="HK">港股</NTab>
            </NTabs>
          </div>
          <NSpace align="center" :size="8">
            <span v-if="selectedCode && !store.diagnosis" class="selected-badge">
              {{ selectedCode }}
              <NButton text size="tiny" @click="clearSelection" style="margin-left:4px">✕</NButton>
            </span>
            <NInput v-model:value="diagCode" :placeholder="diagPlaceholder" style="width:120px" size="small"
              @keyup.enter="runDiagnosis(diagCode)" />
            <NButton @click="runDiagnosis(diagCode)" :loading="store.diagLoading" :disabled="store.diagLoading" size="small" type="primary">
              诊股
            </NButton>
            <NButton @click="refresh" :loading="store.loading" size="small">刷新</NButton>
            <NButton @click="collect" size="small" secondary v-if="store.activeMarket==='CN'">采集</NButton>
          </NSpace>
        </div>
      </NLayoutHeader>

      <!-- Body: 2-column layout -->
      <NLayoutContent>
        <div class="main-grid">
          <!-- Left: Quote table -->
          <div class="left-panel">
            <NCard :title="mktLabel + '行情'" size="small" class="card-full">
              <template #header-extra>
                <NTag size="tiny" :bordered="false">{{ store.quotes.length }} 只</NTag>
              </template>
              <NDataTable :columns="quoteColumns" :data="store.quotes" :loading="store.loading"
                size="small" :row-props="rp" :max-height="'calc(100vh - 160px)'"
                :row-class-name="rowCls" />
            </NCard>
          </div>

          <!-- Right: Detail panel -->
          <div class="right-panel">
            <!-- ====== Diagnosis page (loading + result) ====== -->
            <template v-if="store.diagnosis || store.diagLoading">
              <!-- Progress card (shown during loading, collapsed after done) -->
              <NCard v-if="store.diagLoading" size="small" class="card-diagnosis">
                <template #header>
                  <span style="font-weight:600">AI 诊股进度</span>
                </template>
                <div style="display:flex;align-items:flex-start;gap:24px">
                  <div class="diag-circle" :style="{'--pct':store.diagProgress}">
                    <span class="diag-circle-num">{{ store.diagProgress }}%</span>
                  </div>
                  <div style="flex:1">
                    <!-- Phase groups built dynamically from stage names -->
                    <template v-for="(group, gi) in stageGroups" :key="'g'+gi">
                      <!-- Connector between groups -->
                      <div v-if="gi>0" style="width:1px;height:6px;background:#444;margin-left:6px"></div>
                      <!-- Group label -->
                      <div style="font-size:10px;color:#666;margin:2px 0 1px 0;text-transform:uppercase;letter-spacing:1px">
                        {{ group.label }}
                      </div>
                      <!-- Single-line nodes (Collect, Quality Gate, Manager, Plan, Trader, PM) -->
                      <div v-if="group.type==='single'">
                        <div v-for="s in group.stages" :key="s?.label" style="display:flex;align-items:center;gap:6px;margin-bottom:1px">
                          <span v-if="s.status==='done'" class="diag-check">✓</span>
                          <span v-else-if="s.status==='start'" class="diag-spin"></span>
                          <span v-else style="width:12px;height:12px;border:2px solid #444;border-radius:50%;display:inline-block"></span>
                          <span :style="{color:s.status==='done'?'#aaa':s.status==='start'?'#f0a020':'#555',fontSize:'13px'}">{{ s.label }}</span>
                        </div>
                      </div>
                      <!-- Parallel nodes (7 analysts grid) -->
                      <div v-if="group.type==='parallel'" style="display:flex;flex-wrap:wrap;gap:2px 14px;padding:3px 8px;border:1px dashed #333;border-radius:6px;margin-left:10px">
                        <template v-for="s in group.stages" :key="s?.label">
                          <span v-if="s.status==='done'" class="diag-check">✓</span>
                          <span v-else-if="s.status==='start'" class="diag-spin"></span>
                          <span v-else style="width:10px;height:10px;border:2px solid #444;border-radius:50%;display:inline-block;flex-shrink:0"></span>
                          <span :style="{color:s.status==='done'?'#aaa':'#f0a020',fontSize:'12px',marginRight:'8px'}">{{ s.label }}</span>
                        </template>
                      </div>
                      <!-- Sequential nodes (debate rounds, risk rounds) -->
                      <div v-if="group.type==='sequence'" style="display:flex;flex-direction:column;gap:1px;margin-left:6px">
                        <div v-for="s in group.stages" :key="s?.label" style="display:flex;align-items:center;gap:6px">
                          <span v-if="s.status==='done'" class="diag-check">✓</span>
                          <span v-else-if="s.status==='start'" class="diag-spin"></span>
                          <span v-else style="width:10px;height:10px;border:2px solid #444;border-radius:50%;display:inline-block;flex-shrink:0"></span>
                          <span :style="{color:s.status==='done'?'#aaa':s.status==='start'?'#f0a020':'#555',fontSize:'12px'}">{{ s.label }}</span>
                        </div>
                      </div>
                    </template>
                  </div>
                </div>
              </NCard>

              <!-- Error state -->
              <NCard v-if="store.diagnosis?.error && !store.diagLoading" size="small" class="card-diagnosis">
                <template #header>
                  <div class="diag-header">
                    <NTag :bordered="false" size="small" type="error">错误</NTag>
                    <span class="diag-title">诊股失败</span>
                    <NButton text size="tiny" type="primary" @click="store.diagnosis=null; store.diagStages=[]">← 返回</NButton>
                  </div>
                </template>
                <p style="margin:8px 0">{{ store.diagnosis.error }}</p>
                <p style="color:#888;font-size:13px">{{ store.diagnosis.help }}</p>
              </NCard>

              <!-- Full report (shown after diagLoading is done) -->
              <NCard v-if="store.diagnosis && !store.diagnosis.error && !store.diagLoading" size="small" class="card-diagnosis">
                <template #header>
                  <div class="diag-header">
                    <NTag :bordered="false" size="small" :type="mktTagType">{{ mktLabel }}</NTag>
                    <span class="diag-title">{{ store.diagnosis.tickerName }}({{ store.diagnosis.ticker }}) 诊股报告</span>
                    <NButton text size="tiny" type="primary" @click="store.diagnosis=null; store.diagStages=[]">← 返回</NButton>
                  </div>
                </template>
                <div class="diag-decision">
                  <div class="dbox" :class="store.diagnosis.decision">
                    <div class="dl">{{ decisionLabel(store.diagnosis.decision) }}</div>
                    <div class="dc">置信度 {{ store.diagnosis.confidence }}%</div>
                    <div v-if="store.diagnosis.position>0" class="dc" style="color:#a0e0a0">仓位 {{ store.diagnosis.position }}%</div>
                  </div>
                  <p class="reason">{{ store.diagnosis.reasoning }}</p>
                </div>
                <NCollapse>
                  <NCollapseItem title="分析师报告 (7份)" name="r">
                    <div v-for="r in store.diagnosis.analystReports" :key="r.role" class="analyst-row">
                      <NTag size="small" :type="r.sentiment==='bullish'?'success':r.sentiment==='bearish'?'error':'warning'">
                        {{ roleLabel(r.role) }}</NTag>
                      <span class="analyst-summary">{{ r.summary }}</span>
                    </div>
                  </NCollapseItem>
                  <NCollapseItem title="投资计划" name="plan" v-if="store.diagnosis.investmentPlan">
                    <pre class="debate">{{ store.diagnosis.investmentPlan }}</pre>
                  </NCollapseItem>
                  <NCollapseItem title="交易方案" name="trader" v-if="store.diagnosis.tradingPlan">
                    <pre class="debate">{{ store.diagnosis.tradingPlan }}</pre>
                  </NCollapseItem>
                  <NCollapseItem title="风险辩论" name="risk" v-if="store.diagnosis.riskDebateSummary">
                    <pre class="debate">{{ store.diagnosis.riskDebateSummary }}</pre>
                  </NCollapseItem>
                  <NCollapseItem title="多轮辩论" name="d">
                    <pre class="debate">{{ store.diagnosis.debateSummary }}</pre>
                  </NCollapseItem>
                </NCollapse>
              </NCard>
            </template>

            <!-- ====== Chart + Indicators page ====== -->
            <template v-if="!store.diagnosis && !store.diagLoading">
              <!-- K-line chart -->
              <NCard v-if="store.kline.length" title="K线图" size="small" class="card-kline">
                <template #header-extra>
                  <span v-if="selectedCode" class="chart-label">{{ selectedCode }}</span>
                </template>
                <KLineChart :data="store.kline" />
              </NCard>

              <!-- A-share screener -->
              <NCard v-if="store.activeMarket==='CN'" title="选股信号" size="small" class="card-indicator">
                <template #header-extra><NButton size="tiny" @click="store.runScreener()">运行</NButton></template>
                <NDataTable v-if="store.signals.length" :columns="sc" :data="store.signals" size="small" />
                <NEmpty v-if="!store.signals.length" description="点击「运行」获取 MA 金叉信号" style="padding:20px" />
              </NCard>

              <!-- US/HK indicators -->
              <NCard v-if="store.activeMarket!=='CN'" title="技术指标" size="small" class="card-indicator">
                <template #header-extra>
                  <NSpace :size="4">
                    <NButton size="tiny" :type="indName==='macd'?'primary':'default'" @click="fetchIndicator('macd')">MACD</NButton>
                    <NButton size="tiny" :type="indName==='rsi'?'primary':'default'" @click="fetchIndicator('rsi')">RSI</NButton>
                    <NButton size="tiny" :type="indName==='kdj'?'primary':'default'" @click="fetchIndicator('kdj')">KDJ</NButton>
                    <NButton size="tiny" :type="indName==='boll'?'primary':'default'" @click="fetchIndicator('boll')">BOLL</NButton>
                    <NButton size="tiny" :type="indName==='ma'?'primary':'default'" @click="fetchIndicator('ma')">MA</NButton>
                  </NSpace>
                </template>
                <NDataTable v-if="indicatorData.length" :data="indicatorData.slice(-20)" size="small"
                  :columns="indColumns" :max-height="220" />
                <NEmpty v-if="!indicatorData.length" description="点击左侧行情列表中的股票，再选择指标查看" style="padding:20px" />
              </NCard>

              <!-- Empty state -->
              <NCard v-if="!store.kline.length && (!store.signals.length || store.activeMarket!=='CN')"
                size="small" class="card-placeholder">
                <NEmpty description="点击左侧股票查看 K 线，或输入代码点击「诊股」获取 AI 分析" />
              </NCard>
            </template>
          </div>
        </div>
      </NLayoutContent>
    </NLayout>
  </NConfigProvider>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { darkTheme, NConfigProvider, NLayout, NLayoutHeader, NLayoutContent,
  NCard, NDataTable, NButton, NSpace, NInput, NTag, NCollapse,
  NCollapseItem, NTabs, NTab, NEmpty } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import KLineChart from './components/KLineChart.vue'
import { useMarketStore } from './stores/market'
import type { Market } from './stores/market'

const store = useMarketStore()
const diagCode = ref('600519')
const indicatorData = ref<any[]>([])
const indColumns = ref<DataTableColumns>([])
const indName = ref('')
const selectedCode = ref('')
const _lastKlineMkt = ref<Market>('CN')

// Dynamic SSE stage grouping — adapts to any number of nodes
const stageGroups = computed(() => {
  const stages = store.diagStages
  if (!stages.length) return []
  const groups: any[] = []
  let i = 0

  function node(s: any) { return s }
  function add(label: string, type: string, stages: any[]) {
    if (stages.length) groups.push({ label, type, stages })
  }

  // Collect
  if (i < stages.length && stages[i].label.includes('采集')) {
    add('数据采集', 'single', [stages[i++]]);
  }
  // 7 Analysts (parallel)
  const analysts: any[] = []
  while (i < stages.length && stages[i].label.match(/技术|基本面|情绪|新闻|政策|解禁|游资/)) {
    analysts.push(stages[i++])
  }
  add('分析师并行', 'parallel', analysts)
  // Quality Gate
  if (i < stages.length && stages[i].label.includes('质量')) {
    add('数据质量', 'single', [stages[i++]]);
  }
  // Manager
  if (i < stages.length && stages[i].label.includes('研报')) {
    add('研报综合', 'single', [stages[i++]]);
  }
  // Debate rounds
  const debate: any[] = []
  while (i < stages.length && stages[i].label.match(/多方|空方/)) {
    debate.push(stages[i++])
  }
  add('多轮辩论 (3轮)', 'sequence', debate)
  // Plan + Trader
  const planTrader: any[] = []
  while (i < stages.length && stages[i].label.match(/投资计划|交易方案/)) {
    planTrader.push(stages[i++])
  }
  if (planTrader.length) add('策略执行', 'single', planTrader)
  // Risk debate rounds
  const risk: any[] = []
  while (i < stages.length && stages[i].label.match(/激进|保守|中性/)) {
    risk.push(stages[i++])
  }
  add('风险辩论 (2轮)', 'sequence', risk)
  // PM
  if (i < stages.length && stages[i].label.includes('决策')) {
    add('最终决策', 'single', [stages[i++]]);
  }
  // Anything remaining
  const rest: any[] = []
  while (i < stages.length) rest.push(stages[i++])
  add('其他', 'sequence', rest)

  return groups
})

const diagPlaceholder = computed(() =>
  store.activeMarket === 'US' ? 'AAPL' : store.activeMarket === 'HK' ? '00700' : '600519')
const mktLabel = computed(() =>
  store.activeMarket === 'US' ? '美股' : store.activeMarket === 'HK' ? '港股' : 'A股')
const mktTagType = computed(() =>
  store.activeMarket === 'US' ? 'info' : store.activeMarket === 'HK' ? 'success' : 'warning')

// ── Quote columns (wider columns for more data) ──────
const quoteColumns = computed<DataTableColumns>(() => {
  if (store.activeMarket === 'US') return [
    { title: '代码', key: 'code', width: 75 },
    { title: '名称', key: 'name', width: 100, ellipsis: { tooltip: true } },
    { title: '现价', key: 'curPrice', width: 80, render: (r: any) => r.curPrice?.toFixed?.(2) ?? '-' },
    { title: '涨跌%', key: 'changePct', width: 85, render: (r: any) => {
      const v = r.changePct; if (v == null) return '-'
      return (+v > 0 ? '+' : '') + (+v).toFixed(2) + '%'
    }},
    { title: 'PE', key: 'pe', width: 60, render: (r: any) => r.pe?.toFixed?.(1) ?? '-' },
    { title: '52周高', key: 'high52w', width: 80, render: (r: any) => r.high52w?.toFixed?.(1) ?? '-' },
    { title: '52周低', key: 'low52w', width: 80, render: (r: any) => r.low52w?.toFixed?.(1) ?? '-' },
    { title: '市值', key: 'marketCap', width: 85, render: (r: any) => {
      const v = r.marketCap; if (v == null) return '-'
      const n = +v; if (n > 1e12) return (n/1e12).toFixed(2)+'T'
      if (n > 1e9) return (n/1e9).toFixed(1)+'B'; return (n/1e8).toFixed(1)+'亿'
    }},
  ]
  if (store.activeMarket === 'HK') return [
    { title: '代码', key: 'code', width: 80 },
    { title: '名称', key: 'name', width: 100, ellipsis: { tooltip: true } },
    { title: '现价', key: 'curPrice', width: 80, render: (r: any) => r.curPrice?.toFixed?.(2) ?? '-' },
    { title: '涨跌%', key: 'changePct', width: 85, render: (r: any) => {
      const v = r.changePct; if (v == null) return '-'
      return (+v > 0 ? '+' : '') + (+v).toFixed(2) + '%'
    }},
    { title: 'PE', key: 'pe', width: 60, render: (r: any) => r.pe?.toFixed?.(1) ?? '-' },
    { title: '最高', key: 'high', width: 75, render: (r: any) => r.high?.toFixed?.(2) ?? '-' },
    { title: '最低', key: 'low', width: 75, render: (r: any) => r.low?.toFixed?.(2) ?? '-' },
    { title: '成交额', key: 'amount', width: 85, render: (r: any) => {
      const v = r.amount; if (v == null) return '-'
      return (+v/1e8).toFixed(1)+'亿'
    }},
  ]
  return [
    { title: '代码', key: 'code', width: 80 },
    { title: '名称', key: 'name', width: 80 },
    { title: '现价', key: 'curPrice', width: 75, render: (r: any) => r.curPrice?.toFixed(2) },
    { title: '涨跌%', key: 'changePct', width: 80, render: (r: any) => {
      const v = r.curPrice != null && r.lastClose != null
        ? ((r.curPrice - r.lastClose) / r.lastClose * 100) : null
      return v != null ? (v > 0 ? '+' : '') + v.toFixed(2) + '%' : '-'
    }},
    { title: 'PE(TTM)', key: 'peTTM', width: 70, render: (r: any) => r.peTTM?.toFixed(1) ?? '-' },
    { title: 'PB', key: 'pb', width: 60, render: (r: any) => r.pb?.toFixed(2) ?? '-' },
    { title: '市值(亿)', key: 'totalValue', width: 90, render: (r: any) => r.totalValue?.toFixed?.(0) ?? '-' },
  ]
})

const sc: DataTableColumns = [
  { title: '代码', key: 'code', width: 80 },
  { title: '信号', key: 'screenerName', width: 90 },
  { title: '得分', key: 'score', width: 55, render: (r: any) => r.score?.toFixed?.(0) },
  { title: '理由', key: 'reason', ellipsis: { tooltip: true } },
]

// ── Row click → select stock, fetch K-line ──────────
const rp = (row: any) => ({
  style: 'cursor:pointer',
  onClick: () => selectStock(row.code || row.ticker),
})

function rowCls(row: any) {
  const code = row.code || row.ticker
  return code === selectedCode.value ? 'row-selected' : ''
}

function selectStock(code: string) {
  selectedCode.value = code
  diagCode.value = code
  _lastKlineMkt.value = store.activeMarket
  store.fetchKLine(code)
  store.diagnosis = null
  indicatorData.value = []
  indName.value = ''
}

function clearSelection() {
  selectedCode.value = ''
  store.kline = []
  indicatorData.value = []
  indName.value = ''
}

// ── Diagnosis ───────────────────────────────────────
async function runDiagnosis(code: string) {
  if (!code) return
  // Auto-select stock for K-line context
  selectStock(code)
  await store.runDiagnosis(code)
}

function decisionLabel(d: string) { return ({ BUY: '买入', OVERWEIGHT: '增持', HOLD: '持有', UNDERWEIGHT: '减持', SELL: '卖出' } as any)[d] || d }
function roleLabel(role: string) { return ({ market: '技术', fundamentals: '基本面', sentiment: '情绪', news: '新闻', policy: '政策', lockup: '解禁', hotMoney: '游资' } as any)[role] || role }

// ── Indicators ──────────────────────────────────────
async function fetchIndicator(name: string) {
  if (!selectedCode.value) return
  indName.value = name
  const m = _lastKlineMkt.value
  const prefix = m === 'US' ? 'us' : 'hk'
  try {
    const r = await fetch(`http://localhost:8080/api/${prefix}/indicator/${selectedCode.value}/${name}`)
    const json = await r.json()
    indicatorData.value = json.data || []
    if (json.data?.length) {
      const keys = Object.keys(json.data[0]).filter(k => k !== 'date')
      indColumns.value = [
        { title: '日期', key: 'date', width: 100 },
        ...keys.map(k => ({ title: k, key: k, width: 80, render: (r: any) => {
          const v = r[k]; return v != null ? (+v).toFixed?.(4) ?? v : '-'
        }})),
      ]
    }
  } catch (e) { console.error(e) }
}

onMounted(() => { store.fetchQuotes('CN'); store.connectEvents() })

function refresh() { store.fetchQuotes() }
function collect() { store.collectData().then((r: any) => alert('采集: ' + r.collected + ' 条')) }
</script>

<style>
body { margin: 0; background: #101014; color: #ccc; }
.app { min-height: 100vh; }

/* ── Header ─────────────────────────────── */
.hdr { display: flex; align-items: center; justify-content: space-between; padding: 0 16px; height: 52px; }
.hdr-l { display: flex; align-items: center; gap: 8px; }
.hdr h2 { margin: 0; font-size: 16px; font-weight: 700; white-space: nowrap; }
.hdr-tabs { margin-left: 8px; }
.selected-badge { font-size: 12px; color: #a0a0e0; background: #a0a0e015; padding: 2px 8px; border-radius: 10px; }

/* ── Main grid: wider left panel ────────── */
.main-grid { display: grid; grid-template-columns: minmax(460px, 1fr) minmax(420px, 1.4fr); gap: 12px; padding: 12px; height: calc(100vh - 52px); }
.left-panel { min-width: 0; overflow: hidden; }
.right-panel { min-width: 0; overflow-y: auto; display: flex; flex-direction: column; gap: 10px; }
.card-full { height: 100%; }
.card-full .n-card__content { padding: 0; }

/* ── Row selection highlight ────────────── */
:deep(.row-selected td) { background: #a0a0e010 !important; }

/* ── Diagnosis ──────────────────────────── */
.diag-header { display: flex; align-items: center; gap: 8px; }
.diag-title { font-size: 14px; font-weight: 600; flex: 1; }
.diag-decision { display: flex; gap: 16px; align-items: flex-start; margin-bottom: 8px; }
.dbox { padding: 12px 20px; border-radius: 10px; text-align: center; min-width: 90px; flex-shrink: 0; }
.dbox.BUY { background: #ef535018; border: 1px solid #ef535040; }
.dbox.OVERWEIGHT { background: #f0a02018; border: 1px solid #f0a02040; }
.dbox.HOLD { background: #88888818; border: 1px solid #88888840; }
.dbox.UNDERWEIGHT { background: #ff980018; border: 1px solid #ff980040; }
.dbox.SELL { background: #26a69a18; border: 1px solid #26a69a40; }
.dl { font-size: 26px; font-weight: 700; }
.BUY .dl { color: #ef5350; }
.OVERWEIGHT .dl { color: #f0a020; }
.HOLD .dl { color: #888; }
.UNDERWEIGHT .dl { color: #ff9800; }
.SELL .dl { color: #26a69a; }
.dc { font-size: 12px; color: #888; margin-top: 2px; }
.reason { margin: 0; line-height: 1.7; font-size: 13px; color: #bbb; flex: 1; }

.analyst-row { display: flex; align-items: flex-start; gap: 8px; margin-bottom: 8px; }
.analyst-summary { font-size: 13px; line-height: 1.5; color: #bbb; }
.debate { font-size: 12px; white-space: pre-wrap; margin: 0; line-height: 1.6; color: #999; }

/* ── Chart & indicators ─────────────────── */
.chart-label { font-size: 12px; color: #a0a0e0; }
.card-placeholder { flex: 1; display: flex; align-items: center; justify-content: center; }

/* ── Diagnosis progress ──────────────────── */
.diag-circle {
  width: 80px; height: 80px; border-radius: 50%;
  background: conic-gradient(#2080f0 calc(var(--pct,0)*1%), #333 0);
  display: flex; align-items: center; justify-content: center; flex-shrink: 0;
}
.diag-circle-num { font-size: 18px; font-weight: 700; color: #fff; }
.diag-check { color: #18a058; font-weight: bold; width: 14px; text-align: center; }
.diag-err { color: #d03050; font-weight: bold; width: 14px; text-align: center; }
.diag-spin {
  width: 12px; height: 12px; border: 2px solid #333; border-top-color: #f0a020;
  border-radius: 50%; animation: spin 0.8s linear infinite;
}
@keyframes spin { to { transform: rotate(360deg); } }
</style>
