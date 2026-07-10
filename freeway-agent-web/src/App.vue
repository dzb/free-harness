<template>
  <NConfigProvider :theme="currentTheme">
    <NMessageProvider>
      <NLayout class="app" :class="{ 'light-mode': isLight }">
      <!-- Header -->
      <NLayoutHeader bordered>
        <div class="hdr">
          <div class="hdr-l">
            <h2>Freeway Agent</h2>
            <NTabs type="bar" :value="store.activeMarket" @update:value="(v: any) => store.switchMarket(v)"
              size="small" class="hdr-tabs">
              <NTab name="CN" :disabled="store.diagLoading">A股</NTab>
              <NTab name="US" :disabled="store.diagLoading">美股</NTab>
              <NTab name="HK" :disabled="store.diagLoading">港股</NTab>
            </NTabs>
            <span class="hdr-health" v-if="healthTopics.length">
              <span v-for="t in healthTopics" :key="t.topic" class="health-dot"
                :class="{ ok: t.ok === true, warn: t.ok === null, fail: t.ok === false }"
                :title="topicLabel(t.topic) + (t.ok === true ? ' ✓' : t.ok === null ? ' ⚠ no data' : ' ✗ ' + (t.err||''))"></span>
            </span>
          </div>
          <NSpace align="center" :size="8">
            <NInput v-model:value="diagCode" :placeholder="diagPlaceholder" style="width:120px" size="small"
              :disabled="store.diagLoading" @keyup.enter="runDiagnosis(diagCode)" />
            <NSelect v-model:value="diagMode" :options="diagModeOptions" size="tiny" style="width:60px" />
            <NSelect v-model:value="investStyle" :options="investStyleOptions" size="tiny" style="width:80px" />
            <NButton @click="runDiagnosis(diagCode)" :loading="store.diagLoading" :disabled="store.diagLoading || chatMode" size="small" type="primary">
              诊股
            </NButton>
            <NButton v-if="store.diagLoading" @click="store.cancelDiagnosis()" size="small" type="warning" secondary>
              ✕ 取消
            </NButton>
            <NButton @click="toggleTheme" size="small" secondary :title="isLight ? '切暗色' : '切日间'">
              {{ isLight ? '☀' : '☾' }}
            </NButton>
            <NButton @click="chatMode = !chatMode" :type="chatMode ? 'warning' : 'default'" size="small" secondary>
              {{ chatMode ? '← 返回' : '对话' }}
            </NButton>
            <NButton @click="refresh" :loading="store.loading" :disabled="store.diagLoading" size="small">刷新</NButton>
            <NButton @click="collect" size="small" secondary :disabled="store.diagLoading" v-if="store.activeMarket==='CN'">采集</NButton>
            <NButton @click="runBatch" size="small" type="primary" secondary
              :loading="batchLoading" :disabled="batchLoading" v-if="store.activeMarket==='CN'">
              批量评分
            </NButton>
            <NButton @click="showBacktest = !showBacktest" size="small" secondary v-if="store.activeMarket==='CN'"
              :type="showBacktest ? 'warning' : 'default'">
              回测
            </NButton>
            <div class="notif-stack" v-if="notifications.length">
              <div v-for="(n,i) in notifications.slice(0,3)" :key="i" class="notif-item"
                :class="{ 'notif-warn': n.type.includes('failed') || n.type.includes('alert'), 'notif-ok': n.type.includes('done') }">
                {{ n.message }}
              </div>
            </div>
          </NSpace>
        </div>
      </NLayoutHeader>

      <!-- Body: 2-column layout -->
      <NLayoutContent>
        <div class="main-grid">
          <!-- Left: Quote table -->
          <div class="left-panel">
            <NCard size="small" class="card-full">
              <template #header>
                <div class="card-hdr">
                  <span>{{ mktLabel }}行情</span>
                  <NSpace align="center" :size="8">
                    <NTag size="tiny" :bordered="false">{{ store.quotes.length }} 只</NTag>
                    <NAutoComplete
                      v-model:value="searchQuery"
                      :options="searchOptions"
                      :loading="searchLoading"
                      placeholder="添加自选..."
                      @update:value="onSearchInput"
                      @select="onSearchSelect"
                      size="tiny"
                      style="width:200px"
                    />
                  </NSpace>
                </div>
              </template>
              <NDataTable :columns="quoteColumns" :data="store.quotes" :loading="store.loading"
                size="small" :row-props="rp"
                :row-class-name="rowCls" />
            </NCard>
          </div>

          <!-- Right: Detail panel -->
          <div class="right-panel">
            <!-- ====== Chat mode ====== -->
            <template v-if="chatMode">
              <ChatView />
            </template>

            <!-- ====== Diagnosis ====== -->
            <template v-else>
            <template v-if="store.diagLoading || store.diagnosis">
              <!-- Progress (collapsible after done) -->
              <NCard v-if="store.diagLoading || showDiag" size="small" class="card-diagnosis">
                <template #header>
                  <div style="display:flex;align-items:center;gap:12px">
                    <span style="font-weight:600">AI 诊股进度</span>
                    <span v-if="store.diagLoading" style="font-size:13px;color:#f0a020;font-weight:700">{{ store.diagProgress }}%</span>
                    <span v-else style="font-size:13px;color:#18a058;font-weight:700">完成 ✓</span>
                    <span v-if="store.diagLoading" style="margin-left:auto;font-size:11px;color:#555">{{ store.diagLabel }}</span>
                    <NButton v-if="!store.diagLoading" text size="tiny" type="primary" style="margin-left:auto"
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
              <!-- Error state -->
              <NCard v-if="store.diagnosis?.error" size="small" class="card-diagnosis">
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

              <!-- Full report (shown below progress after loading) -->
              <NCard v-if="store.diagnosis && !store.diagnosis.error && !store.diagLoading" size="small" class="card-diagnosis">
                <template #header>
                  <div class="diag-header">
                    <NTag :bordered="false" size="small" :type="mktTagType">{{ mktLabel }}</NTag>
                    <span class="diag-title">{{ store.diagnosis.tickerName }}({{ store.diagnosis.ticker }}) 诊股报告</span>
                    <NButton v-if="!showDiag" text size="tiny" type="primary" @click="showDiag = true">← 展开进度</NButton>
                    <NButton text size="tiny" type="primary" @click="downloadMd" class="no-print">下载报告</NButton>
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
                  <NCollapseItem title="投资计划与交易方案" name="plan" v-if="store.diagnosis.investmentPlan || store.diagnosis.tradingPlan">
                    <div v-if="store.diagnosis.investmentPlan">
                      <strong>投资计划</strong>
                      <pre class="debate">{{ store.diagnosis.investmentPlan }}</pre>
                    </div>
                    <div v-if="store.diagnosis.tradingPlan" style="margin-top:12px">
                      <strong>交易方案</strong>
                      <pre class="debate">{{ store.diagnosis.tradingPlan }}</pre>
                    </div>
                  </NCollapseItem>
                  <NCollapseItem title="风险辩论" name="risk" v-if="store.diagnosis.riskDebateSummary">
                    <div class="debate" v-html="formatDebateHtml(store.diagnosis.riskDebateSummary)"></div>
                  </NCollapseItem>
                  <NCollapseItem title="多轮辩论" name="d">
                    <div class="debate" v-html="formatDebateHtml(store.diagnosis.debateSummary)"></div>
                  </NCollapseItem>
                  <NCollapseItem title="分析师报告 (7份)" name="r">
                    <div v-for="r in store.diagnosis.analystReports" :key="r.role" class="analyst-row">
                      <NTag size="small" :type="r.sentiment==='bullish'?'success':r.sentiment==='bearish'?'error':'warning'">
                        {{ roleLabel(r.role) }}</NTag>
                      <span class="analyst-summary">{{ r.summary }}</span>
                    </div>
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
                <KLineChart :data="store.kline" :indicators="chartIndicators" />
              </NCard>

              <!-- A-share indicators -->
              <NCard v-if="store.activeMarket==='CN'" title="技术指标" size="small" class="card-indicator">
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

              <!-- Diagnosis history -->
              <NCard v-if="selectedCode && store.diagHistory.length" title="诊股历史" size="small" class="card-indicator">
                <NDataTable size="small" :data="store.diagHistory" :columns="histColumns" :max-height="300" />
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
                  <div v-if="!memoryEntry.reflection && !memoryEntry.pending && memoryEntry._expand" class="reflection-body" style="color:#666">
                    暂无反思内容
                  </div>
                </div>
              </NCard>

              <!-- Batch scoring results -->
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
                <div v-if="batchSummary" style="margin-top:6px;font-size:12px;color:#888">
                  全量评分共 {{ batchSummary.totalScored }} 只，每策略 Top 10 | 更新时间 {{ batchDate }}
                </div>
              </NCard>

              <!-- Strategy Backtest -->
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
                <div v-if="btLoading" style="padding:20px;text-align:center;color:#888">回测计算中（约 1-2 分钟）...</div>
                <div v-if="btResult?.periods?.length" style="margin-top:8px">
                  <NDataTable size="tiny" :columns="btPeriodColumns" :data="btPeriodData" :max-height="200" />
                </div>
              </NCard>

              <!-- Sector acceleration -->
              <SectorPanel />

              <!-- Empty state -->
              <NCard v-if="!store.kline.length && (!store.signals.length || store.activeMarket!=='CN')"
                size="small" class="card-placeholder">
                <NEmpty description="点击左侧股票查看 K 线，或输入代码点击「诊股」获取 AI 分析" />
              </NCard>
            </template>
            </template> <!-- end v-else for chatMode -->
          </div>
        </div>
      </NLayoutContent>
    </NLayout>
    </NMessageProvider>
  </NConfigProvider>
</template>

<script setup lang="ts">
import { computed, h, onMounted, ref, watch } from 'vue'
import { darkTheme, lightTheme, NConfigProvider, NLayout, NLayoutHeader, NLayoutContent,
  NCard, NDataTable, NButton, NSpace, NInput, NTag, NCollapse,
  NCollapseItem, NTabs, NTab, NEmpty, NSelect, NAutoComplete, NMessageProvider } from 'naive-ui'
import type { DataTableColumns } from 'naive-ui'
import KLineChart from './components/KLineChart.vue'
import ChatView from './components/ChatView.vue'
import SectorPanel from './components/SectorPanel.vue'
import { useMarketStore } from './stores/market'
import type { Market } from './stores/market'

const store = useMarketStore()
const notifications = ref<{type:string, message:string, time:number}[]>([])
// Listen for new notifications from SSE
store.$subscribe((_m, s) => {
  if (s.notifications && s.notifications.length > notifications.value.length) {
    notifications.value = s.notifications.slice(0, 5)
  }
})
const chatMode = ref(false)
const diagCode = ref('600519')
const diagMode = ref("full")
const diagModeOptions = [{label:"深",value:"full"},{label:"浅",value:"light"}]
const investStyle = ref("value")
const investStyleOptions = [
  {label:"价投",value:"value"},{label:"趋势",value:"momentum"},
  {label:"成长",value:"garp"},{label:"量化",value:"quant"}
]
const indicatorData = ref<any[]>([])
const indColumns = ref<DataTableColumns>([])
const indName = ref('')
const chartIndicators = ref<any>(null)
const selectedCode = ref('')
const _lastKlineMkt = ref<Market>('CN')
const expandedNodes = ref(new Set<string>())
const memoryEntry = ref<any>(null)
const reflectLoading = ref(false)
const showDiag = ref(false)

// ── Batch scoring ──────────────────────────────────────
const batchMode = ref(false)
const batchLoading = ref(false)
const batchResult = ref<any>(null)
const batchStrategy = ref('all')
const batchSummary = ref<any>(null)
const batchDate = ref('')

const batchColumns: DataTableColumns = [
  { title: '#', key: 'seq', width: 36, render: (_:any,i:number) => i+1 },
  { title: '代码', key: 'code', width: 72 },
  { title: '名称', key: 'name', width: 84, ellipsis: { tooltip: true } },
  { title: '综合分', key: 'score', width: 68, render: (r:any) => h('span',{
    style:{color: r.score >= 70 ? '#d03050' : r.score >= 60 ? '#f0a020' : '#999', fontWeight:'500'}
  }, r.score?.toFixed?.(1) ?? '-') },
  { title: '信号', key: 'signal', width: 66, render: (r:any) => h(NTag, {
    size:'tiny', type: r.signal==='BUY' ? 'success' : r.signal==='SELL' ? 'error' : 'warning',
    bordered: false }, () => r.signal) },
  { title: '技术', key: 'techScore', width: 44, render: (r:any) => r.techScore?.toFixed?.(0) ?? '-' },
  { title: '基本面', key: 'fundamentalScore', width: 56, render: (r:any) => r.fundamentalScore?.toFixed?.(0) ?? '-' },
  { title: '推荐理由', key: 'reason', ellipsis: { tooltip: true } },
]

const batchDisplay = computed(() => {
  if (!batchResult.value) return []
  if (batchStrategy.value === 'all') {
    return (batchResult.value.overall || []).map((s:any,i:number) => ({...s, _idx: i+1}))
  }
  const pick = batchResult.value.strategies?.find((s:any) => s.strategy === batchStrategy.value)
  return (pick?.picks || []).map((s:any,i:number) => ({...s, _idx: i+1}))
})

function switchBatchStrategy(v: string) { batchStrategy.value = v }

async function runBatch() {
  if (batchLoading.value) return
  batchLoading.value = true
  batchResult.value = null
  try {
    // 触发评分
    await fetch('/api/batch/run', { method: 'POST' })
    // 读取荐股结果
    const r = await fetch('/api/batch/recommendations')
    if (!r.ok) throw new Error('评分失败')
    const data = await r.json()
    batchResult.value = data
    batchDate.value = data.date || new Date().toLocaleDateString('zh-CN')
    batchStrategy.value = 'all'
    // 同时读 summary
    const s = await fetch('/api/batch/status')
    if (s.ok) batchSummary.value = await s.json()
  } catch (e: any) {
    alert('批量评分失败: ' + e.message)
  } finally {
    batchLoading.value = false
  }
}

// ── Backtest ────────────────────────────────────────────
const showBacktest = ref(false)
const btStrategy = ref('momentum')
const btStrategyOptions = [
  {label:'价值型',value:'value'},{label:'动量型',value:'momentum'},{label:'GARP',value:'garp'}
]
const btLoading = ref(false)
const btResult = ref<any>(null)

const btPeriodColumns = [
  { title:'日期', key:'date', width:88 },
  { title:'组合净值', key:'portfolioNav', width:80, render:(r:any) => r.portfolioNav?.toFixed?.(4) },
  { title:'基准净值', key:'benchmarkNav', width:80, render:(r:any) => r.benchmarkNav?.toFixed?.(4) },
  { title:'本期收益', key:'periodReturn', width:72, render:(r:any) => h('span',{
    style:{color:r.periodReturn >= 0 ? '#d03050' : '#18a058'}
  }, (r.periodReturn >= 0 ? '+' : '') + (r.periodReturn * 100)?.toFixed?.(1) + '%') },
  { title:'基准收益', key:'benchReturn', width:72, render:(r:any) => ((r.benchReturn * 100)?.toFixed?.(1) ?? '') + '%' },
  { title:'持仓', key:'holdings', ellipsis:{tooltip:true}, render:(r:any) => r.holdings?.length ?? 0 },
]
const btPeriodData = computed(() => btResult.value?.periods?.slice() ?? [])

function fmtPct(v:any) {
  if (v == null) return '-'
  return (v >= 0 ? '+' : '') + (v * 100).toFixed(1) + '%'
}

async function runBacktest() {
  btLoading.value = true
  btResult.value = null
  try {
    const r = await fetch(`/api/backtest/run?strategy=${btStrategy.value}&topN=30&start=2025-10-01`, {method:'POST'})
    if (!r.ok) throw new Error('回测失败')
    btResult.value = await r.json()
  } catch (e: any) {
    alert('回测失败: ' + e.message)
  } finally {
    btLoading.value = false
  }
}

// ── Watchlist search ──────────────────────────────────────
const searchQuery = ref('')
const searchLoading = ref(false)
let searchTimer: any = null

const searchOptions = computed(() =>
  store.searchResults.map(r => ({
    label: `${r.code}  ${r.name}`,
    value: r.code,
  }))
)

function onSearchInput(v: string) {
  searchQuery.value = v
  if (searchTimer) clearTimeout(searchTimer)
  if (v && v.length >= 1) searchLoading.value = true
  searchTimer = setTimeout(async () => {
    await store.searchStocks(v)
    searchLoading.value = false
  }, 200)
}

function onSearchSelect(code: string) {
  store.addToWatchlist(store.activeMarket, code)
  searchQuery.value = ''
  store.searchResults = []
}

// Canonical order for sorting stages within each phase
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

// Group SSE stages by label pattern — order-independent
const stageGroups = computed(() => {
  const all = store.diagStages
  if (!all.length) return []

  function orderOf(s: any) { return STAGE_ORDER[s.label] || 99 }
  function makeGroup(label: string, type: string, items: any[]) {
    items.sort((a, b) => orderOf(a) - orderOf(b))
    const doneCount = items.filter((s: any) => s.status === 'done').length
    return { label, type, stages: items, doneCount }
  }

  // Classify each stage by its label — order matches DAG execution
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
  // neutral_debate + observer run in parallel after debates, before plan/trader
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

const diagPlaceholder = computed(() =>
  store.activeMarket === 'US' ? 'AAPL' : store.activeMarket === 'HK' ? '00700' : '600519')
const mktLabel = computed(() =>
  store.activeMarket === 'US' ? '美股' : store.activeMarket === 'HK' ? '港股' : 'A股')
const mktTagType = computed(() =>
  store.activeMarket === 'US' ? 'info' : store.activeMarket === 'HK' ? 'success' : 'warning')

// ── Quote columns (wider columns for more data) ──────
const delCol = { title: '', key: '_del', width: 22, render: (r: any) =>
  h('span', { style: 'cursor:pointer;color:#d03050;font-size:12px;line-height:1',
    innerHTML: '&#x2716;',
    onClick: (e: Event) => { e.stopPropagation(); store.removeFromWatchlist(store.activeMarket, r.code||r.ticker) } }) }

const quoteColumns = computed<DataTableColumns>(() => {
  if (store.activeMarket === 'US') return [
    delCol,
    { title: '代码', key: 'code', minWidth: 0 },
    { title: '名称', key: 'name', width: 72, ellipsis: { tooltip: true } },
    { title: '现价', key: 'curPrice', width: 80, render: (r: any) => r.curPrice?.toFixed?.(2) ?? '-' },
    { title: '涨跌%', key: 'changePct', width: 76, render: (r: any) => {
      const v = r.changePct; if (v == null) return '-'
      const color = +v > 0 ? '#d03050' : +v < 0 ? '#18a058' : '#999'
      return h('span', { style: { color, fontWeight: '500' } }, (+v > 0 ? '+' : '') + (+v).toFixed(2) + '%')
    }},
    { title: 'PE', key: 'pe', width: 60, render: (r: any) => {
      const v = r.pe; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: 'PE(TTM)', key: 'peTtm', width: 68, render: (r: any) => {
      const v = r.peTtm; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: '52周高', key: 'high52w', width: 66, render: (r: any) => r.high52w?.toFixed?.(1) ?? '-' },
    { title: '52周低', key: 'low52w', width: 66, render: (r: any) => r.low52w?.toFixed?.(1) ?? '-' },
    { title: '市值', key: 'marketCap', width: 72, align: 'right', render: (r: any) => {
      const v = r.marketCap; if (v == null) return '-'
      const n = +v; if (n > 1e12) return (n/1e12).toFixed(2)+'T'
      if (n > 1e9) return (n/1e9).toFixed(1)+'B'; return (n/1e8).toFixed(1)+'亿'
    }},
  ]
  if (store.activeMarket === 'HK') return [
    delCol,
    { title: '代码', key: 'code', minWidth: 0 },
    { title: '名称', key: 'name', width: 72, ellipsis: { tooltip: true } },
    { title: '现价', key: 'curPrice', width: 80, render: (r: any) => r.curPrice?.toFixed?.(2) ?? '-' },
    { title: '涨跌%', key: 'changePct', width: 76, render: (r: any) => {
      const v = r.changePct; if (v == null) return '-'
      const color = +v > 0 ? '#d03050' : +v < 0 ? '#18a058' : '#999'
      return h('span', { style: { color, fontWeight: '500' } }, (+v > 0 ? '+' : '') + (+v).toFixed(2) + '%')
    }},
    { title: 'PE', key: 'pe', width: 60, render: (r: any) => {
      const v = r.pe; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: 'PE(TTM)', key: 'peTtm', width: 68, render: (r: any) => {
      const v = r.peTtm; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: '最高', key: 'high', width: 64, render: (r: any) => r.high?.toFixed?.(2) ?? '-' },
    { title: '最低', key: 'low', width: 64, render: (r: any) => r.low?.toFixed?.(2) ?? '-' },
    { title: '成交额', key: 'amount', width: 72, align: 'right', render: (r: any) => {
      const v = r.amount; if (v == null) return '-'
      return (+v/1e8).toFixed(1)+'亿'
    }},
  ]
  return [
    delCol,
    { title: '代码', key: 'code', minWidth: 0 },
    { title: '名称', key: 'name', width: 72, ellipsis: { tooltip: true } },
    { title: '现价', key: 'curPrice', width: 76, render: (r: any) => r.curPrice?.toFixed(2) },
    { title: '涨跌%', key: 'changePct', width: 76, render: (r: any) => {
      const v = r.curPrice != null && r.lastClose != null
        ? ((r.curPrice - r.lastClose) / r.lastClose * 100) : null
      if (v == null) return '-'
      const color = v > 0 ? '#d03050' : v < 0 ? '#18a058' : '#999'
      return h('span', { style: { color, fontWeight: '500' } }, (v > 0 ? '+' : '') + v.toFixed(2) + '%')
    }},
    { title: 'PE', key: 'pe', width: 60, render: (r: any) => {
      const v = r.pe; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: 'PE(TTM)', key: 'peTtm', width: 68, render: (r: any) => {
      const v = r.peTtm; if (v == null) return '-'
      return +v < 0 ? Math.round(v) : (+v).toFixed(1)
    }},
    { title: 'PB', key: 'pb', width: 60, render: (r: any) => r.pb?.toFixed(2) ?? '-' },
    { title: '市值(亿)', key: 'totalValue', width: 72, align: 'right', render: (r: any) => {
      const v = r.totalValue; if (v == null) return '-'
      return (+v).toFixed(0)
    }},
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
  store.fetchDiagHistory(code)
  if (!store.diagLoading) store.diagnosis = null  // preserve running diagnosis
  indicatorData.value = []
  indName.value = ''
  chartIndicators.value = null
  fetchMemory(code)
  fetchChartOverlays(code, _lastKlineMkt.value)
}

// ── Diagnosis ───────────────────────────────────────
function marketFromCode(code: string): Market {
  if (/^\d{5}$/.test(code) && code.startsWith('0')) return 'HK'
  if (/^[A-Z]{1,5}$/.test(code.toUpperCase())) return 'US'
  return 'CN'
}

async function runDiagnosis(code: string) {
  if (!code) return
  showDiag.value = true
  const mkt = marketFromCode(code)
  selectedCode.value = code
  diagCode.value = code
  _lastKlineMkt.value = mkt
  store.diagnosis = null
  indicatorData.value = []
  indName.value = ''
  await store.fetchKLine(code, mkt)
  await store.runDiagnosis(code, undefined, diagMode.value, investStyle.value)
}

function decisionLabel(d: string) { return ({ BUY: '买入', OVERWEIGHT: '增持', HOLD: '持有', UNDERWEIGHT: '减持', SELL: '卖出' } as any)[d] || d }
function downloadMd() {
  const d = store.diagnosis
  if (!d) return
  const lines: string[] = []
  lines.push(`# ${d.tickerName} (${d.ticker}) 诊股报告`)
  lines.push(`> 日期: ${d.date} | 决策: **${d.decision}** | 置信度: ${d.confidence}% | 仓位: ${d.position}%`)
  lines.push('')
  lines.push('## 投资决策')
  lines.push(d.reasoning)
  lines.push('')
  if (d.investmentPlan || d.tradingPlan) {
    lines.push('## 投资计划与交易方案')
    if (d.investmentPlan) { lines.push(d.investmentPlan); lines.push('') }
    if (d.tradingPlan) { lines.push(d.tradingPlan); lines.push('') }
  }
  if (d.riskDebateSummary) { lines.push('## 风险辩论'); lines.push(d.riskDebateSummary); lines.push('') }
  lines.push('## 多轮辩论')
  lines.push(d.debateSummary)
  lines.push('')
  lines.push('## 分析师报告')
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
function roleLabel(role: string) { return ({ role_market: '技术', role_fundamentals: '基本', role_sentiment: '情绪', role_news: '新闻', role_policy: '政策', role_lockup: '解禁', role_hot_money: '游资' } as any)[role] || role }
function topicLabel(t: string) { return ({ QUOTE: '行情', KLINE_DAILY: 'K线', KLINE_WEEKLY: '周K', KLINE_MONTHLY: '月K', NEWS: '新闻', FINANCIALS: '财务', SENTIMENT: '情绪', FUND_FLOW: '资金', SIGNALS: '信号', INDUSTRY: '行业' } as any)[t] || t }

// Format debate text — add spacing between rounds and sections
function formatDebateHtml(text: string) {
  if (!text) return ''
  // Escape HTML
  let s = text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  // === Section headers === → styled block
  s = s.replace(/^={3,}\s*(.+?)\s*={3,}/gm, '<div class="debate-hdr">$1</div>')
  // Round headers: 第N轮: → styled block (compact)
  s = s.replace(/^(第\d+轮:)/gm, '<div class="debate-round">$1</div>')
  // Labeled lines: 多方:, 空方:, 激进:, 保守:, 中性: → bold + indent
  s = s.replace(/^(多方|空方|激进|保守|中性):\s*/gm, '<span class="debate-side">$1</span> ')
  // Wrap each content line in a debate-line div, skip empty lines
  s = s.split('\n').map(line => {
    const t = line.trim()
    if (!t) return null
    if (t.startsWith('<div')) return line  // already wrapped
    return '<div class="debate-line">' + line + '</div>'
  }).filter(Boolean).join('\n')
  return s
}

// ── Chart overlays ────────────────────────────────
function extractOverlay(key: string, data: any[]) {
  return data.map((r: any) => ({ time: r.date, value: r[key] }))
}

async function fetchChartOverlays(code: string, mkt: string) {
  const prefix = mkt === 'US' ? 'us' : mkt === 'HK' ? 'hk' : 'cn'
  try {
    const [maR, bollR] = await Promise.all([
      fetch(`/api/${prefix}/indicator/${code}/ma`).then(r => r.json()),
      fetch(`/api/${prefix}/indicator/${code}/boll`).then(r => r.json()),
    ])
    if (maR.data?.length || bollR.data?.length) {
      chartIndicators.value = {
        ma5: maR.data?.length ? extractOverlay('ma5', maR.data) : [],
        ma10: maR.data?.length ? extractOverlay('ma10', maR.data) : [],
        ma20: maR.data?.length ? extractOverlay('ma20', maR.data) : [],
        boll: bollR.data?.length ? bollR.data.map((r: any) => ({
          time: r.date, upper: r.upper, middle: r.middle, lower: r.lower
        })) : [],
      }
    }
  } catch (e) { console.error('chart overlays:', e) }
}

// ── Indicators ──────────────────────────────────────
async function fetchCnIndicator(name: string) {
  if (!selectedCode.value) return
  indName.value = name
  try {
    const r = await fetch(`/api/cn/indicator/${selectedCode.value}/${name}`)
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

async function fetchIndicator(name: string) {
  if (!selectedCode.value) return
  indName.value = name
  const m = _lastKlineMkt.value
  const prefix = m === 'US' ? 'us' : 'hk'
  try {
    const r = await fetch(`/api/${prefix}/indicator/${selectedCode.value}/${name}`)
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

// Refresh memory panel when investment style changes
watch(investStyle, () => {
  if (selectedCode.value) fetchMemory(selectedCode.value)
})

// ── Memory / Reflection ───────────────────────────────────
async function fetchMemory(code: string) {
  try {
    const styleParam = investStyle.value ? `?investStyle=${investStyle.value}` : ''
    const r = await fetch(`/api/memory/${code}${styleParam}`)
    if (r.ok) {
      memoryEntry.value = await r.json()
      memoryEntry.value._expand = false
    } else {
      memoryEntry.value = null
    }
  } catch { memoryEntry.value = null }
}

async function triggerReflect(code: string) {
  reflectLoading.value = true
  try {
    const styleParam = investStyle.value ? `?investStyle=${investStyle.value}` : ''
    const r = await fetch(`/api/memory/${code}/reflect${styleParam}`, { method: 'POST' })
    if (r.ok) {
      memoryEntry.value = await r.json()
      memoryEntry.value._expand = true
    }
  } catch (e) { console.error(e) }
  reflectLoading.value = false
}

// ── Diagnosis history columns ────────────────────────────
const histColumns = [
  { title: '日期', key: 'date', width: 100 },
  { title: '决策', key: 'decision', width: 90, render: (r: any) => {
    const d = r.decision
    const color = d === 'BUY' || d === 'OVERWEIGHT' ? '#ef5350' : d === 'SELL' || d === 'UNDERWEIGHT' ? '#26a69a' : '#888'
    return h('span', { style: `color:${color};font-weight:600` }, decisionLabel(d))
  }},
  { title: '置信度', key: 'confidence', width: 70, render: (r: any) => r.confidence + '%' },
  { title: '仓位', key: 'position', width: 60, render: (r: any) => r.position + '%' },
]

// ── Health ───────────────────────────────────────────────
const healthTopics = ref<{topic:string, ok:boolean}[]>([])
const healthError = ref('')

async function fetchHealth() {
  try {
    const r = await fetch('/api/datafeed')
    const data = await r.json()
    healthTopics.value = Object.entries(data.topics || {})
      .filter(([k,_]) => k !== 'empty')
      .map(([k,v]) => {
        if (typeof v === 'boolean') return { topic: k, ok: v }
        if (v.registered === false) return { topic: k, ok: false, err: 'no adapter' }
        if (v.error) return { topic: k, ok: false, err: v.error }
        if (v.available) return { topic: k, ok: true }
        return { topic: k, ok: null, err: 'no data' }
      })
    healthError.value = ''
  } catch (e: any) { healthError.value = e.message || 'unreachable' }
}

onMounted(() => { store.fetchQuotes('CN'); store.connectEvents(); fetchHealth() })

function refresh() { store.fetchQuotes() }
function collect() { store.collectData().then((r: any) => alert('采集: ' + r.collected + ' 条')) }

// ── Theme toggle ──────────────────────────────────────
const isLight = ref(false)
const warmLight = {
  common: {
    primaryColor: '#D4850A',
    primaryColorHover: '#E8963E',
    primaryColorPressed: '#B8730A',
    primaryColorSuppl: '#F0C060',
    infoColor: '#D4A24E',
    successColor: '#7A9D54',
    warningColor: '#D4850A',
    errorColor: '#C0503C',
    bodyColor: '#FFF8F2',
    cardColor: '#FFFFFF',
    popoverColor: '#FFFFFF',
    inputColor: '#FFFBF7',
    modalColor: '#FFFFFF',
    tableColor: '#FFFDF9',
    textColor1: '#3D2B14',
    textColor2: '#5C4220',
    textColor3: '#8B7355',
    borderColor: '#333333',
    dividerColor: '#F0E0D0',
    closeColor: '#8B7355',
    closeColorHover: '#5C4220',
  },
}
const currentTheme = computed(() => isLight.value
  ? Object.assign({}, lightTheme, warmLight)
  : darkTheme)

function toggleTheme() { isLight.value = !isLight.value }
</script>

<style>
html, body { height: 100%; overflow: hidden; }
body { margin: 0; background: #101014; color: #ccc; }
.app { height: 100vh; overflow: hidden; display: flex; flex-direction: column; }
.app .n-layout-content { flex: 1; overflow: hidden; }

/* ── Header ─────────────────────────────── */
.hdr { display: flex; align-items: center; justify-content: space-between; padding: 0 16px; height: 52px; }
.hdr-l { display: flex; align-items: center; gap: 8px; }
.hdr h2 { margin: 0; font-size: 16px; font-weight: 700; white-space: nowrap; }
.hdr-tabs { margin-left: 8px; }
.card-hdr { display: flex; align-items: center; justify-content: space-between; width: 100%; }
.bt-metrics { display: grid; grid-template-columns: 1fr 1fr 1fr; gap: 6px; }
.bt-metric { background: #1a1a2e; border-radius: 4px; padding: 6px 8px; display: flex; flex-direction: column; align-items: center; }
.light-mode .bt-metric { background: #f5f5f5; }
.bt-label { font-size: 11px; color: #888; }
.bt-val { font-size: 14px; font-weight: 700; }
.bt-val.up { color: #d03050; }
.bt-val.down { color: #18a058; }
.hdr-health { display: inline-flex; align-items: center; gap: 6px; margin-left: 24px; }
.health-dot { width: 8px; height: 8px; border-radius: 50%; background: #555; flex-shrink: 0; }
.health-dot.ok { background: #18a058; }
.health-dot.warn { background: #d4a017; }
.health-dot.fail { background: #d03050; }
.health-item { display: inline-flex; align-items: center; font-size: 10px; margin: 0 3px; }
.health-item.ok { color: #18a058; }
.health-item.fail { color: #d03050; }
/* ── Main grid: wider left panel ────────── */
.main-grid { display: grid; grid-template-columns: minmax(360px, 0.85fr) minmax(420px, 1.5fr); gap: 8px; padding: 8px; height: 100%; }
.left-panel { min-width: 0; overflow-y: auto; }
.right-panel { min-width: 0; overflow-y: auto; display: flex; flex-direction: column; gap: 10px; }
.card-full { height: 100%; display: flex; flex-direction: column; }
.card-full .n-card__content { flex: 1; overflow: auto; }
.card-full .n-card__content { padding: 0; flex: 1; overflow: auto; }
.card-full .n-data-table { font-size: 14px; table-layout: fixed; width: 100%; }
.card-full .n-data-table-th { padding: 5px 8px !important; font-size: 13px; font-weight: 600; white-space: nowrap; }
.card-full .n-data-table-td { padding: 4px 8px !important; line-height: 1.6; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

/* ── Notifications ──────────────────────── */
.notif-stack { position: fixed; bottom: 12px; right: 12px; z-index: 9999; display: flex; flex-direction: column; gap: 4px; max-width: 320px; }
.notif-item { font-size: 12px; padding: 6px 10px; border-radius: 6px; background: #1a1a2e; border: 1px solid #2a2a3e; color: #ccc; line-height: 1.4; }
.notif-item.notif-warn { border-color: #d0305040; background: #d0305010; color: #e08080; }
.notif-item.notif-ok { border-color: #18a05840; background: #18a05810; color: #80d0a0; }

/* ── Row selection highlight ────────────── */
:deep(.row-selected td) { background: #a0a0e010 !important; }

/* ── Diagnosis ──────────────────────────── */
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
.debate .debate-hdr:first-child { margin-top: 0; }
.debate .debate-round { font-weight: 600; color: #b8a0e0; font-size: 14px; margin: 2px 0 1px; }
.debate .debate-side { font-weight: 600; color: #8bc4f0; display: inline-block; min-width: 3.2em; }
.debate .debate-line { padding: 0; }
/* Collapse item spacing and alignment — content aligns with title text */
.diag-decision + .n-collapse .n-collapse-item__content-inner { padding: 0 16px 0 20px; }
.n-collapse-item .n-collapse-item__header { padding: 6px 16px 6px 0; }
.n-collapse-item__content-wrapper { padding: 0 !important; }

/* ── Progress timeline ─────────────────── */
.progress-timeline { display: flex; flex-direction: column; gap: 0; }
.phase-group { border-left: 2px solid #2a2a3e; padding-left: 14px; margin-bottom: 10px; }
.phase-label { font-size: 14px; color: #888; letter-spacing: 1px; margin-bottom: 6px; font-weight: 600; }
.phase-nodes { display: flex; flex-direction: column; gap: 4px; }
.phase-node { display: flex; align-items: center; gap: 8px; font-size: 15px; flex-wrap: wrap; }
.phase-node .node-dot { width: 10px; height: 10px; border-radius: 50%; flex-shrink: 0;
  border: 2px solid #444; background: transparent; }
.phase-node.done .node-dot { background: #26a69a; border-color: #26a69a; }
.phase-node.active .node-dot { background: #f0a020; border-color: #f0a020; animation: pulse 1s infinite; }
.phase-node .node-label { color: #aaa; }
.phase-node.done .node-label { color: #ccc; }
.phase-node.active .node-label { color: #f0a020; }
.phase-node .node-tag { font-size: 11px; padding: 1px 5px; border-radius: 3px; }
.phase-node .node-tag.up { color: #ef5350; background: #ef535015; }
.phase-node .node-tag.down { color: #26a69a; background: #26a69a15; }
.phase-node .node-summary { font-size: 13px; color: #999; width: 100%; margin-left: 18px; line-height: 1.5;
  white-space: pre-wrap; cursor: pointer; }
.phase-node .node-summary .expand-toggle { font-size: 11px; color: #2080f0; white-space: nowrap; }

.phase-analysts { display: flex; flex-wrap: wrap; gap: 4px 10px; }
.analyst-badge { display: flex; align-items: center; gap: 4px; font-size: 12px;
  color: #aaa; padding: 3px 8px; border-radius: 4px; background: #1a1a2e; }
.analyst-badge .analyst-dot { width: 6px; height: 6px; border-radius: 50%; flex-shrink: 0;
  border: 2px solid #444; background: transparent; }
.analyst-badge.done { color: #888; }
.analyst-badge.done .analyst-dot { background: #26a69a; border-color: #26a69a; }
.analyst-badge.active { color: #f0a020; }
.analyst-badge.active .analyst-dot { background: #f0a020; border-color: #f0a020; animation: pulse 1s infinite; }
.analyst-badge.error { color: #d03050; }
.analyst-badge.error .analyst-dot { background: #d03050; border-color: #d03050; }

@keyframes pulse { 0%,100%{opacity:1} 50%{opacity:0.3} }

/* ── Chart & indicators ─────────────────── */
.chart-label { font-size: 12px; color: #a0a0e0; }
.card-placeholder { flex: 1; display: flex; align-items: center; justify-content: center; }

/* ── Reflection panel ─────────────────── */
.reflection-entry { font-size: 14px; line-height: 1.6; }
.reflection-hdr { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.reflection-decision { font-weight: 700; font-size: 14px; padding: 1px 6px; border-radius: 3px; }
.reflection-decision.BUY { color: #ef5350; background: #ef535015; }
.reflection-decision.OVERWEIGHT { color: #f0a020; background: #f0a02015; }
.reflection-decision.HOLD { color: #888; background: #88888815; }
.reflection-decision.UNDERWEIGHT { color: #ff9800; background: #ff980015; }
.reflection-decision.SELL { color: #26a69a; background: #26a69a15; }
.reflection-date { color: #888; font-size: 12px; }
.reflection-return { font-weight: 600; font-size: 14px; }
.reflection-return.up { color: #ef5350; }
.reflection-return.down { color: #26a69a; }
.reflection-alpha { font-size: 12px; color: #888; }
.reflection-body { margin-top: 6px; padding: 8px; background: #151525; border-radius: 6px; max-height: 200px; overflow-y: auto; }
.reflection-text { font-size: 13px; white-space: pre-wrap; margin: 0; color: #aaa; line-height: 1.6; }
.reflection-pending { font-size: 12px; color: #888; margin-top: 6px; display: flex; align-items: center; gap: 8px; }

/* ── Light mode overrides (warm amber palette) ────────── */
.light-mode .health-dot.fail { background: #C03020; }
.light-mode .health-dot.warn { background: #B8960F; }
.light-mode .health-dot.ok { background: #3A8D34; }
.light-mode .main-grid { height: 100%; }
.light-mode .notif-item { background: #FFF8F2; border: 2px solid #222; color: #111; font-weight: 500; }
.light-mode .notif-item.notif-warn { border-color: #C03020; background: #C0503C10; color: #801010; }
.light-mode .notif-item.notif-ok { border-color: #5A8D34; background: #7A9D5410; color: #3A5D14; }
.light-mode :deep(.row-selected td) { background: #F0C06020 !important; }
.light-mode .dbox { border-width: 2px; }
.light-mode .dbox.BUY { background: #C0503C10; border: 2px solid #C0503C; }
.light-mode .dbox.OVERWEIGHT { background: #D4850A10; border: 2px solid #D4850A; }
.light-mode .dbox.HOLD { background: #8B735510; border: 2px solid #8B7355; }
.light-mode .dbox.UNDERWEIGHT { background: #D4A24E10; border: 2px solid #D4A24E; }
.light-mode .dbox.SELL { background: #7A9D5410; border: 2px solid #7A9D54; }
.light-mode .reason { color: #111; }
.light-mode .analyst-summary { color: #111; }
.light-mode .debate { color: #1a1a1a; }
.light-mode .debate .debate-hdr { color: #222; border-bottom-color: #ccc; }
.light-mode .debate .debate-round { color: #6b3fa0; }
.light-mode .debate .debate-side { color: #1a6bb5; }
.light-mode .phase-group { border-left: 1px solid #222; }
.light-mode .phase-label { color: #333; font-weight: 700; }
.light-mode .phase-node .node-dot { border: 2px solid #555; }
.light-mode .phase-node .node-label { color: #111; }
.light-mode .phase-node.done .node-label { color: #000; }
.light-mode .phase-node .node-summary { color: #222; }
.light-mode .reflection-body { border: 2px solid #333; }
.light-mode .reflection-text { color: #111; }
.light-mode { --n-card-border: 2px solid #555; }
.light-mode .reflection-body { background: #FFF8F2; }
.light-mode .reflection-text { color: #5C4220; }

@media print {
  .no-print { display: none !important; }
}

</style>
