<template>
  <div class="main-grid">
    <div class="left-panel">
      <NCard size="small" class="card-full">
        <template #header>
          <div class="card-hdr">
            <span>{{ mktLabel }}行情</span>
            <NSpace align="center" :size="8">
              <NTag size="tiny" :bordered="false">{{ marketStore.quotes.length }} 只</NTag>
              <NAutoComplete
                v-model:value="searchQuery"
                :options="searchOptions"
                :loading="searchLoading"
                placeholder="添加自选..."
                @update:value="onSearchInput"
                @select="onSearchSelect"
                size="small"
                style="width:200px"
              />
            </NSpace>
          </div>
        </template>
        <div v-if="marketStore.quoteError" class="quote-error">
          <span class="quote-error-text">{{ marketStore.quoteError }}</span>
          <NButton size="tiny" text type="primary" :loading="marketStore.loading"
            @click="marketStore.fetchQuotes()">重试</NButton>
        </div>
        <NDataTable v-if="marketStore.quotes.length || marketStore.loading"
          class="quote-table"
          :columns="quoteColumns" :data="marketStore.quotes" :loading="marketStore.loading"
          size="small" :row-props="rp" :row-class-name="rowCls" />
        <NEmpty v-else :description="marketStore.quoteError ? '行情暂不可用' : '暂无自选行情，在上方搜索代码添加'"
          style="padding: 48px 20px">
          <template #extra>
            <NButton v-if="marketStore.quoteError" size="small" @click="marketStore.fetchQuotes()">重新加载</NButton>
            <span v-else style="font-size:12px;color:var(--text-3)">也可以直接输入代码点「诊股」</span>
          </template>
        </NEmpty>
      </NCard>
    </div>

    <div class="right-panel">
      <DiagnosisPanel v-if="diagStore.diagnosis || diagStore.diagLoading" />

      <NCard v-if="marketStore.kline.length" title="K线图" size="small" class="card-kline">
        <template #header-extra>
          <span v-if="selectedCode" class="chart-label">{{ selectedCode }}</span>
        </template>
        <KLineChart :data="marketStore.kline" :indicators="chartIndicators" />
      </NCard>

      <NCard v-if="marketStore.activeMarket==='CN'" title="技术指标" size="small" class="card-indicator">
        <template #header-extra>
          <NSpace :size="4">
            <NButton size="tiny" :type="indName==='macd'?'primary':'default'" @click="fetchCnIndicator('macd')">MACD</NButton>
            <NButton size="tiny" :type="indName==='rsi'?'primary':'default'" @click="fetchCnIndicator('rsi')">RSI</NButton>
            <NButton size="tiny" :type="indName==='kdj'?'primary':'default'" @click="fetchCnIndicator('kdj')">KDJ</NButton>
            <NButton size="tiny" :type="indName==='boll'?'primary':'default'" @click="fetchCnIndicator('boll')">BOLL</NButton>
            <NButton size="tiny" :type="indName==='ma'?'primary':'default'" @click="fetchCnIndicator('ma')">MA</NButton>
          </NSpace>
        </template>
        <NDataTable v-if="indicatorData.length" :data="indicatorData.slice(-20)" size="small"
          :columns="indColumns" :max-height="220" />
        <NEmpty v-if="!indicatorData.length" description="选择指标查看" style="padding:20px" />
      </NCard>

      <NCard v-if="marketStore.activeMarket==='CN'" title="选股信号" size="small" class="card-indicator">
        <template #header-extra><NButton size="tiny" @click="marketStore.runScreener()">运行</NButton></template>
        <NDataTable v-if="marketStore.signals.length" :columns="sc" :data="marketStore.signals" size="small" />
        <NEmpty v-if="!marketStore.signals.length" description="点击「运行」获取 MA 金叉信号" style="padding:20px" />
      </NCard>

      <NCard v-if="marketStore.activeMarket!=='CN'" title="技术指标" size="small" class="card-indicator">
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

      <NCard v-if="selectedCode && diagStore.diagHistory.length" title="诊股历史" size="small" class="card-indicator">
        <template #header-extra>
          <span style="font-size:11px;color:var(--text-3)">点击行查看完整报告</span>
        </template>
        <NDataTable size="small" :data="diagStore.diagHistory" :columns="histColumns"
          :max-height="300" :row-props="historyRowProps" />
      </NCard>

      <NCard v-if="selectedCode && memoryEntry" title="反思历史" size="small" class="card-indicator">
        <div class="reflection-entry">
          <div class="reflection-hdr">
            <span class="reflection-decision" :class="memoryEntry.decision">{{ decisionLabel(memoryEntry.decision) }}</span>
            <span class="reflection-date">{{ memoryEntry.date }}</span>
            <span v-if="memoryEntry.rawReturn" class="reflection-return"
              :class="memoryEntry.rawReturn.startsWith('+')?'up':'down'">{{ memoryEntry.rawReturn }}</span>
            <span v-if="memoryEntry.alphaReturn" class="reflection-alpha">α {{ memoryEntry.alphaReturn }}</span>
            <NButton v-if="memoryEntry.pending" size="tiny" type="primary"
              @click="triggerReflect(memoryEntry.ticker)" :loading="reflectLoading">反思</NButton>
            <NButton v-else size="tiny" text @click="memoryEntry._expand = !memoryEntry._expand">
              {{ memoryEntry._expand ? '收起' : '展开反思' }}
            </NButton>
          </div>
          <div v-if="memoryEntry.pending" class="reflection-pending">
            等待下次诊断或点击「反思」计算实际收益
          </div>
          <div v-if="memoryEntry.reflection && memoryEntry._expand" class="reflection-body">
            <pre class="reflection-text">{{ memoryEntry.reflection }}</pre>
          </div>
          <div v-if="!memoryEntry.reflection && !memoryEntry.pending && memoryEntry._expand" class="reflection-body" style="color:var(--text-3)">
            暂无反思内容
          </div>
        </div>
      </NCard>

      <NCard v-if="batchResult" size="small" class="card-batch">
        <template #header>
          <div class="card-hdr">
            <span style="font-weight:600">批量评分</span>
            <NSpace :size="6">
              <NTag size="tiny" :bordered="false">{{ batchDate }}</NTag>
              <NButton size="tiny" text @click="batchResult = null">✕ 关闭</NButton>
            </NSpace>
          </div>
        </template>
        <NTabs type="line" size="small" :value="batchStrategy" @update:value="(v:any)=>switchBatchStrategy(v)">
          <NTab name="all">综合 Top 10</NTab>
          <NTab name="value">价值型</NTab>
          <NTab name="momentum">动量型</NTab>
          <NTab name="garp">成长型(GARP)</NTab>
        </NTabs>
        <div style="margin-top:8px">
          <NDataTable size="small" :columns="batchColumns" :data="batchDisplay"
            :loading="batchLoading" :max-height="420" />
        </div>
        <div v-if="batchSummary" style="margin-top:8px;font-size:12px;color:var(--text-3)">
          全量评分共 {{ batchSummary.totalScored }} 只，每策略 Top 10 | 更新时间 {{ batchDate }}
        </div>
      </NCard>

      <NCard v-if="showBacktest" size="small" class="card-batch">
        <template #header>
          <div class="card-hdr">
            <span style="font-weight:600">策略回测</span>
            <NSpace :size="6">
              <NSelect v-model:value="btStrategy" :options="btStrategyOptions" size="tiny" style="width:90px" />
              <NButton @click="runBacktest" size="tiny" type="primary" :loading="btLoading">运行</NButton>
              <NButton size="tiny" text @click="showBacktest = false">✕</NButton>
            </NSpace>
          </div>
        </template>
        <div v-if="btResult" class="bt-metrics">
          <div class="bt-metric"><span class="bt-label">总收益</span><span class="bt-val" :class="btResult.metrics?.totalReturn >= 0 ? 'up' : 'down'">{{ fmtPct(btResult.metrics?.totalReturn) }}</span></div>
          <div class="bt-metric"><span class="bt-label">基准</span><span class="bt-val">{{ fmtPct(btResult.metrics?.benchmarkReturn) }}</span></div>
          <div class="bt-metric"><span class="bt-label">年化</span><span class="bt-val">{{ fmtPct(btResult.metrics?.annualizedReturn) }}</span></div>
          <div class="bt-metric"><span class="bt-label">夏普</span><span class="bt-val">{{ btResult.metrics?.sharpe?.toFixed?.(2) }}</span></div>
          <div class="bt-metric"><span class="bt-label">回撤</span><span class="bt-val down">{{ fmtPct(btResult.metrics?.maxDrawdown) }}</span></div>
          <div class="bt-metric"><span class="bt-label">胜率</span><span class="bt-val">{{ fmtPct(btResult.metrics?.winRate) }}</span></div>
        </div>
        <div v-if="btLoading" style="padding:24px;text-align:center;color:var(--text-3)">回测计算中（约 1-2 分钟）...</div>
        <div v-if="btResult?.records?.length" style="margin-top:8px">
          <NDataTable size="small" :columns="btRecordColumns" :data="btRecordData" :max-height="200" />
        </div>
      </NCard>

      <SectorPanel />

      <NCard v-if="!marketStore.kline.length && (!marketStore.signals.length || marketStore.activeMarket!=='CN')"
        size="small" class="card-placeholder">
        <NEmpty description="点击左侧股票查看 K 线，或输入代码点击「诊股」获取 AI 分析" />
      </NCard>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, h, onMounted, ref } from 'vue'
import { useBatchRun } from '../composables/useBatchRun'
import { useBacktestRun } from '../composables/useBacktestRun'
import { fmtPct } from '../composables/useBacktestRun'
import { useRoute } from 'vue-router'
import { NCard, NDataTable, NButton, NSpace, NTag, NTabs, NTab, NEmpty, NSelect, NAutoComplete } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import KLineChart from '../components/KLineChart.vue'
import SectorPanel from '../components/SectorPanel.vue'
import DiagnosisPanel from '../components/DiagnosisPanel.vue'
import { useMarketStore, type QuoteRow, type SignalRow } from '../stores/market'
import { useDiagnosisStore, type DiagHistoryEntry } from '../stores/diagnosis'
import { useUiStore } from '../stores/ui'

const route = useRoute()
const marketStore = useMarketStore()
const diagStore = useDiagnosisStore()
const uiStore = useUiStore()

const selectedCode = computed({
  get: () => marketStore.selectedCode,
  set: (v: string) => { marketStore.selectedCode = v },
})
/**
 * 指标行：后端 /indicator 返回"日期 + 若干指标列"的动态形状，列名不固定 →
 * 用 unknown 索引，渲染时再窄化。
 */
type IndicatorRow = { date?: string } & Record<string, unknown>
/** 图表叠加线：轻量图表按 {time,value} 吃；time 为交易日字符串。 */
interface OverlayPoint { time?: string; value?: unknown }
interface BollPoint { time?: string; upper?: unknown; middle?: unknown; lower?: unknown }
interface ChartIndicators { ma5: OverlayPoint[]; ma10: OverlayPoint[]; ma20: OverlayPoint[]; boll: BollPoint[] }
/** 反思历史条目（/api/memory/{code}）。 */
interface MemoryEntry {
  ticker: string
  decision?: string
  date?: string
  rawReturn?: string
  alphaReturn?: string
  pending?: boolean
  reflection?: string
  _expand?: boolean
}

const indicatorData = ref<IndicatorRow[]>([])
const indColumns = ref<DataTableColumns>([])
const indName = ref('')
const chartIndicators = ref<ChartIndicators | null>(null)
const memoryEntry = ref<MemoryEntry | null>(null)
const reflectLoading = ref(false)

// ── Batch ──

// 批量评分/回测状态机单源（轮次 2 去重：HomeView/BatchView/BacktestView 曾三份复制）
const { batchLoading, batchResult, batchStrategy, batchSummary, batchDate,
        batchColumns, batchDisplay, switchBatchStrategy, runBatch } = useBatchRun()
const { btStrategy, btStrategyOptions, btLoading, btResult,
        btRecordColumns, btRecordData, runBacktest } = useBacktestRun()

// ── Backtest ──（状态机单源 useBacktestRun，轮次 2）
const showBacktest = ref(false)

// ── Search ──
const searchQuery = ref('')
const searchLoading = ref(false)
let searchTimer: ReturnType<typeof setTimeout> | null = null

const searchOptions = computed(() =>
  marketStore.searchResults.map(r => ({
    label: `${r.code}  ${r.name}`,
    value: r.code,
  }))
)

function onSearchInput(v: string) {
  searchQuery.value = v
  if (searchTimer) clearTimeout(searchTimer)
  if (v && v.length >= 1) searchLoading.value = true
  searchTimer = setTimeout(async () => {
    await marketStore.searchStocks(v)
    searchLoading.value = false
  }, 200)
}

function onSearchSelect(code: string) {
  marketStore.addToWatchlist(marketStore.activeMarket, code)
  searchQuery.value = ''
  marketStore.searchResults = []
}

const mktLabel = computed(() => 'A股')

// ── Quote columns ──
// 删除按钮默认隐藏，行悬停才显现——静态 10 个红叉会被误读成行情异常
const delCol: DataTableColumns<QuoteRow>[number] = { title: '', key: '_del', width: 28, className: 'del-cell', render: (r) =>
  h('span', { class: 'del-btn', title: '移出自选',
    style: 'cursor:pointer;font-size:12px;line-height:1',
    innerHTML: '&#x2716;',
    onClick: (e: Event) => { e.stopPropagation(); marketStore.removeFromWatchlist(marketStore.activeMarket, r.code || r.ticker || '') } }) }

const quoteColumns = computed<DataTableColumns<QuoteRow>>(() => {
  return [
    delCol,
    { title: '代码', key: 'code', width: 72 },
    { title: '名称', key: 'name', width: 78, ellipsis: { tooltip: true } },
    { title: '现价', key: 'curPrice', width: 68, align: 'right', render: (r: QuoteRow) => r.curPrice?.toFixed(2) ?? '-' },
    { title: '涨跌%', key: 'changePct', width: 74, align: 'right', render: (r: QuoteRow) => {
      const v = r.curPrice != null && r.lastClose != null
        ? ((r.curPrice - r.lastClose) / r.lastClose * 100) : null
      if (v == null) return '-'
      const color = v > 0 ? 'var(--danger)' : v < 0 ? 'var(--success)' : 'var(--text-3)'
      return h('span', { style: { color, fontWeight: '600' } }, (v > 0 ? '+' : '') + v.toFixed(2) + '%')
    }},
    { title: 'PE', key: 'pe', width: 62, align: 'right', render: (r: QuoteRow) => {
      const v = r.pe; if (v == null) return '-'
      return v < 0 ? Math.round(v) : v.toFixed(1)
    }},
  ]
})

const sc: DataTableColumns<SignalRow> = [
  { title: '代码', key: 'code', width: 80 },
  { title: '信号', key: 'screenerName', width: 90 },
  { title: '得分', key: 'score', width: 55, render: (r: SignalRow) => r.score?.toFixed?.(0) },
  { title: '理由', key: 'reason', ellipsis: { tooltip: true } },
]

const rp = (row: QuoteRow) => ({
  style: 'cursor:pointer',
  onClick: () => selectStock(row.code || row.ticker || ''),
})

function rowCls(row: QuoteRow) {
  const code = row.code || row.ticker || ''
  return code === selectedCode.value ? 'row-selected' : ''
}

function selectStock(code: string) {
  selectedCode.value = code
  marketStore.fetchKLine(code)
  diagStore.fetchDiagHistory(code, uiStore.defaultInvestStyle)
  if (!diagStore.diagLoading) diagStore.diagnosis = null
  indicatorData.value = []
  indName.value = ''
  chartIndicators.value = null
  fetchMemory(code)
  fetchChartOverlays(code, marketStore.activeMarket)
}

function extractOverlay(key: string, data: IndicatorRow[]): OverlayPoint[] {
  return data.map((r) => ({ time: r.date, value: r[key] }))
}

async function fetchChartOverlays(code: string, _mkt: string) {
  const prefix = 'cn'
  try {
    const [maR, bollR] = await Promise.all([
      fetch(`/api/${prefix}/indicator/${code}/ma`).then(r => r.json()),
      fetch(`/api/${prefix}/indicator/${code}/boll`).then(r => r.json()),
    ])
    if (code !== selectedCode.value) return   // 已切走，丢弃慢响应（审计 A4）
    if (maR.data?.length || bollR.data?.length) {
      chartIndicators.value = {
        ma5: maR.data?.length ? extractOverlay('ma5', maR.data) : [],
        ma10: maR.data?.length ? extractOverlay('ma10', maR.data) : [],
        ma20: maR.data?.length ? extractOverlay('ma20', maR.data) : [],
        boll: bollR.data?.length ? bollR.data.map((r: IndicatorRow): BollPoint => ({
          time: r.date, upper: r.upper, middle: r.middle, lower: r.lower
        })) : [],
      }
    }
  } catch (e) { console.error('chart overlays:', e) }
}

async function fetchCnIndicator(name: string) {
  const code = selectedCode.value
  if (!code) return
  indName.value = name
  try {
    const r = await fetch(`/api/cn/indicator/${encodeURIComponent(code)}/${name}`)
    const json = await r.json()
    if (code !== selectedCode.value) return   // 已切走，丢弃慢响应（审计 A4）
    indicatorData.value = json.data || []
    if (json.data?.length) {
      const keys = Object.keys(json.data[0]).filter(k => k !== 'date')
      indColumns.value = [
        { title: '日期', key: 'date', width: 100 },
        ...keys.map(k => ({ title: k, key: k, width: 80, render: (r: IndicatorRow) => {
          const v = r[k]
          return v != null ? Number(v).toFixed(4) : '-'
        }})),
      ]
    }
  } catch (e) { console.error(e) }
}

async function fetchIndicator(name: string) {
  if (!selectedCode.value) return
  indName.value = name
  const prefix = 'cn'
  try {
    const r = await fetch(`/api/${prefix}/indicator/${selectedCode.value}/${name}`)
    const json = await r.json()
    indicatorData.value = json.data || []
    if (json.data?.length) {
      const keys = Object.keys(json.data[0]).filter(k => k !== 'date')
      indColumns.value = [
        { title: '日期', key: 'date', width: 100 },
        ...keys.map(k => ({ title: k, key: k, width: 80, render: (r: IndicatorRow) => {
          const v = r[k]
          return v != null ? Number(v).toFixed(4) : '-'
        }})),
      ]
    }
  } catch (e) { console.error(e) }
}

async function fetchMemory(code: string) {
  try {
    const styleParam = uiStore.defaultInvestStyle ? `?investStyle=${uiStore.defaultInvestStyle}` : ''
    const r = await fetch(`/api/memory/${encodeURIComponent(code)}${styleParam}`)
    const body = r.ok ? await r.json() : null
    if (code !== selectedCode.value) return   // 已切走，丢弃慢响应（审计 A4）
    if (body) {
      const entry: MemoryEntry = body
      entry._expand = false
      memoryEntry.value = entry
    } else {
      memoryEntry.value = null
    }
  } catch { if (code === selectedCode.value) memoryEntry.value = null }
}

async function triggerReflect(code: string) {
  reflectLoading.value = true
  try {
    const styleParam = uiStore.defaultInvestStyle ? `?investStyle=${uiStore.defaultInvestStyle}` : ''
    const r = await fetch(`/api/memory/${code}/reflect${styleParam}`, { method: 'POST' })
    if (r.ok) {
      const entry: MemoryEntry = await r.json()
      entry._expand = true
      memoryEntry.value = entry
    }
  } catch (e) { console.error(e) }
  reflectLoading.value = false
}

/** 决策档位 → 中文（未知档位原样返回）。 */
const DECISION_LABELS: Readonly<Record<string, string>> = {
  BUY: '买入', OVERWEIGHT: '增持', HOLD: '持有', UNDERWEIGHT: '减持', SELL: '卖出',
}
function decisionLabel(d?: string) {
  return (d && DECISION_LABELS[d]) || d || ''
}

const histColumns: DataTableColumns<DiagHistoryEntry> = [
  { title: '日期', key: 'date', width: 100 },
  // 审计 2026-11-18-R2 A2：quick（pm-loop）落账但不冒充正式诊断——历史表显式标记类型
  { title: '类型', key: 'orchestration', width: 70, render: (r: DiagHistoryEntry) =>
    r.orchestration === 'pm-loop'
      ? h('span', { style: 'color:var(--warning);font-size:11px' }, '快速')
      : h('span', { style: 'color:var(--text-3);font-size:11px' }, 'DAG')
  },
  { title: '决策', key: 'decision', width: 90, render: (r: DiagHistoryEntry) => {
    const d = r.decision
    const color = d === 'BUY' || d === 'OVERWEIGHT' ? 'var(--danger)'
      : d === 'SELL' || d === 'UNDERWEIGHT' ? 'var(--success)' : 'var(--text-3)'
    return h('span', { style: `color:${color};font-weight:600` }, decisionLabel(d))
  }},
  // 模板字面量：undefined 时与原 `undefined + '%'` 输出一致（"undefined%"）
  { title: '置信度', key: 'confidence', width: 70, render: (r: DiagHistoryEntry) => `${r.confidence}%` },
  { title: '仓位', key: 'position', width: 60, render: (r: DiagHistoryEntry) => `${r.position}%` },
]

/** Clicking a history row restores that day's full report instead of re-running. */
function historyRowProps(row: DiagHistoryEntry) {
  return {
    style: 'cursor:pointer',
    onClick: () => {
      // quick 记录没有投资计划/仓位——显式提示，避免被当成正式 DAG 结论
      if (row?.orchestration === 'pm-loop') {
        window.alert('这是快速分析（PM 编排），不含投资计划与仓位建议。\n需要正式诊断请在对话中回复「深度诊断」。')
      }
      diagStore.loadHistoryEntry(row)
    },
  }
}

onMounted(() => {
  if (route.query.batch === 'true') runBatch()
  if (route.query.backtest === 'true') showBacktest.value = true
})
</script>

<style scoped>
/* 行情失败提示：细条 + 可重试，不遮挡已有快照 */
.quote-error {
  display: flex; align-items: center; justify-content: space-between; gap: 10px;
  padding: 7px 12px; margin: 0 12px 8px;
  background: var(--warning-soft); border: 1px solid color-mix(in srgb, var(--warning) 35%, transparent);
  border-radius: 8px;
}
.quote-error-text { font-size: 12px; color: var(--warning); line-height: 1.5; }
/* 自选表列多且面板窄：收紧单元格内边距，保证 6 位代码和 PE 不被截断 */
.quote-table :deep(.n-data-table-th),
.quote-table :deep(.n-data-table-td) { padding-left: 8px !important; padding-right: 8px !important; }
.quote-table :deep(.del-cell) { padding-left: 4px !important; padding-right: 2px !important; text-align: center; }
:deep(.del-btn) { color: var(--text-3); opacity: .22; transition: opacity .12s ease, color .12s ease; }
:deep(.n-data-table-tr:hover .del-btn) { opacity: .75; }
:deep(.del-btn:hover) { color: var(--danger); opacity: 1; }
/* 窄屏触控没有 hover：直接露出来，避免无法删除自选 */
@media (hover: none) { :deep(.del-btn) { opacity: .55; } }
.reflection-entry { padding: 2px 0; }
.reflection-hdr { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; font-size: 12px; }
.reflection-decision { font-size: 11px; font-weight: 600; padding: 2px 8px; border-radius: 999px; background: var(--surface-3); color: var(--text-2); }
.reflection-decision.BUY { color: var(--danger); background: var(--danger-soft); }
.reflection-decision.SELL { color: var(--success); background: var(--success-soft); }
.reflection-date { color: var(--text-3); font-variant-numeric: tabular-nums; }
.reflection-return { font-weight: 600; font-variant-numeric: tabular-nums; }
.reflection-return.up { color: var(--danger); }
.reflection-return.down { color: var(--success); }
.reflection-alpha { color: var(--text-3); font-size: 11px; }
.reflection-pending { margin-top: 6px; font-size: 12px; color: var(--text-3); }
.reflection-body { margin-top: 8px; }
.reflection-text { margin: 0; white-space: pre-wrap; font-size: 12px; line-height: 1.7; color: var(--text-2); background: var(--surface-2); border: 1px solid var(--border); border-radius: 8px; padding: 10px 12px; max-height: 260px; overflow: auto; }
</style>
