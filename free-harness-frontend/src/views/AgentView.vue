<script setup lang="ts">
/**
 * Agent 状态面（前端 agent 化 F2，frontend-agent-design §2）——
 * agent 自主性在 web 上的可见性：能力池 / 心跳 / 任务表 / 长期记忆 / 标定提案审批。
 * 全部消费既有观测面 API，零后端逻辑。
 */
import { onMounted, ref } from 'vue'
import { apiGet, apiPost } from '../api/client'
import { errText } from '../utils/errors'
import {
  NButton, NCard, NSpace, NTabPane, NTabs, NTag, useMessage,
} from 'naive-ui'
import { fetchAbilities, type AbilityMeta } from '../api/tools'

const message = useMessage()
const tab = ref('abilities')

// ── 观测面返回形状（都是 JSON，字段全可选——缺字段时模板有 ?. / ?? 兜底）──
/** 心跳状态：下一窗口 / 执行中 / 最近报告 / 未竟笔记。 */
interface HeartbeatStatus { nextWindows?: string; inFlight?: boolean; lastReport?: string; scratchpad?: string }
/** 任务表：任务名 → 状态文案。 */
type SchedulerStatus = Record<string, string>
/** 记忆召回条目。 */
interface MemHit { key: string; type?: string; hits?: number }
/** 记忆统计。 */
interface MemStats {
  total?: number
  expiredPendingPurge?: number
  byType?: Record<string, number>
  byPrincipal?: Record<string, number>
  topHits?: MemHit[]
}
/** 采集新鲜度 / 覆盖 / 源降级观测。 */
interface DataStats {
  latestDate?: string
  collected?: number
  totalStocks?: number
  fallback?: { sinaFallbackEnabled?: boolean; sinaFallbackOk?: number; sinaFallbackRejected?: number }
}
interface DataHealth { stats?: DataStats; readiness?: unknown }
interface RuntimeModule { name?: string; type?: string }
interface ExtensionContribution { valueType?: string; id?: string }
interface ExtensionEntry { entryType?: string; contributions?: ExtensionContribution[] }
/** 容器装配描述（freeway describe()：元数据快照，无实例无配置值）。 */
interface RuntimeDescription {
  application?: string
  state?: string
  profiles?: string[]
  configKeys?: Record<string, unknown>
  container?: {
    bindings?: unknown[]
    modules?: RuntimeModule[]
    extensions?: ExtensionEntry[]
  }
}


// ── 能力池 ──
const abilities = ref<AbilityMeta[]>([])
const abilitiesLoading = ref(false)
async function loadAbilities() {
  abilitiesLoading.value = true
  try { abilities.value = await fetchAbilities() } catch (e) { message.error(errText(e)) }
  finally { abilitiesLoading.value = false }
}

// ── 心跳 ──
const heartbeat = ref<HeartbeatStatus | null>(null)
async function loadHeartbeat() {
  try { heartbeat.value = await apiGet<HeartbeatStatus>('/api/heartbeat/status') }
  catch (e) { heartbeat.value = null; message.error('心跳状态加载失败: ' + errText(e)) }
}

// ── 任务表 ──
const scheduler = ref<SchedulerStatus | null>(null)
const triggering = ref('')
async function loadScheduler() {
  try { scheduler.value = await apiGet<SchedulerStatus>('/api/scheduler/status') }
  catch (e) { scheduler.value = null; message.error('任务表加载失败: ' + errText(e)) }
}
async function trigger(name: string) {
  triggering.value = name
  try {
    // apiPost 返回的是已解析 JSON（非 2xx 会抛），没有 .ok/.status——旧写法恒走失败分支
    await apiPost<void>(`/api/scheduler/trigger/${name}`)
    message.success(`已触发 ${name}`)
    await loadScheduler()
  } catch (e) { message.error('触发失败: ' + errText(e)) } finally { triggering.value = '' }
}

// ── 长期记忆 ──
const memStats = ref<MemStats | null>(null)
const memTopHits = ref<MemHit[]>([])
async function loadMemory() {
  try {
    const d = await apiGet<MemStats>('/api/memory/stats')
    memStats.value = d
    memTopHits.value = d.topHits ?? []
  } catch (e) { memStats.value = null; message.error('记忆统计加载失败: ' + errText(e)) }
}

// ── 标定提案 ──
interface Proposal { id: string; strategy_id: string; knob: string; current_value?: string;
  proposed_value: string; hypothesis?: string; status: string; baseline_metrics?: string;
  candidate_metrics?: string; note?: string }
const proposals = ref<Proposal[]>([])
const proposalsLoading = ref(false)
async function loadProposals() {
  proposalsLoading.value = true
  try {
    const d = await apiGet<{ proposals: Proposal[] }>('/api/calibration/proposals')
    proposals.value = d.proposals ?? []
  } catch (e) { proposals.value = []; message.error('提案加载失败: ' + errText(e)) } finally { proposalsLoading.value = false }
}
async function decideProposal(id: string, decision: 'approved' | 'rejected') {
  try {
    // apiPost 第二参是请求体，不是 fetch init——旧写法把 {method,headers,body} 整个发出去，
    // 后端读不到 decision（返回 400）。批准/拒绝按钮此前从未成功过。
    await apiPost(`/api/calibration/proposals/${id}/decide`, {
      decision,
      note: `web 审批 ${new Date().toLocaleString()}`,
    })
    message.success(`提案 ${decision === 'approved' ? '已批准' : '已拒绝'}`)
    await loadProposals()
  } catch (e) { message.error(errText(e)) }
}

function parseMetrics(s?: string): Record<string, unknown> | null {
  if (!s) return null
  try { return JSON.parse(s) } catch { return null }
}

// ── 数据健康（采集新鲜度 / 覆盖 / 源降级观测）──
const dataHealth = ref<DataHealth | null>(null)
const dataHealthLoading = ref(false)
async function loadDataHealth() {
  dataHealthLoading.value = true
  try {
    const stats = await apiGet<DataStats>('/api/data/stats')
    // 就绪检查是自由 JSON（原样 JSON.stringify 展示）→ 保持 unknown，不做形状假设
    const readiness = await apiGet('/api/data/readiness').catch(() => null)
    dataHealth.value = { stats, readiness }
  } catch (e) { dataHealth.value = null; message.error('数据健康加载失败: ' + errText(e)) }
  finally { dataHealthLoading.value = false }
}

// ── 容器装配（freeway 2.0.0 describe() API）──
const runtimeDesc = ref<RuntimeDescription | null>(null)
const runtimeLoading = ref(false)
async function loadRuntime() {
  runtimeLoading.value = true
  try { runtimeDesc.value = await apiGet<RuntimeDescription>('/api/runtime/description') }
  catch (e) { runtimeDesc.value = null; message.error('运行时描述加载失败: ' + errText(e)) }
  finally { runtimeLoading.value = false }
}
/** 诊断角色目录条目。 */
interface RoleInfo { id: string; identity: string; displayName: string; duty: string; right: string }
const roles = ref<RoleInfo[]>([])
const rolesLoading = ref(false)
async function loadRoles() {
  rolesLoading.value = true
  try { roles.value = (await apiGet<{ roles: RoleInfo[] }>('/api/roles')).roles }
  catch { roles.value = [] }
  finally { rolesLoading.value = false }
}
const routes = ref<{ method: string; path: string }[]>([])
async function loadRoutes() {
  try { routes.value = await apiGet<{ method: string; path: string }[]>('/api/routes') }
  catch { routes.value = [] }
}

onMounted(() => {
  loadAbilities(); loadHeartbeat(); loadScheduler(); loadMemory(); loadProposals()
  loadRuntime(); loadRoutes(); loadDataHealth(); loadRoles()
})
</script>

<template>
  <div class="agent-view">
    <NTabs v-model:value="tab" type="line" animated>
      <!-- 诊断角色目录（RoleCatalog 单源，轮次 7 治理） -->
      <NTabPane name="roles" tab="诊断角色">
        <NSpace vertical>
          <NButton size="small" @click="loadRoles" :loading="rolesLoading">刷新</NButton>
          <div v-if="rolesLoading && !roles.length" class="loading-hint">正在加载角色目录…</div>
          <NCard size="small" title="诊断角色目录（14 角色：id / prompt 身份 / 显示名 / 职责 / 权限）">
            <div v-for="r in roles" :key="r.id" class="tool-line">
              <NTag size="small" :bordered="false">{{ r.id }}</NTag>
              <span class="tool-desc">
                <b>{{ r.displayName }}</b>（{{ r.identity }}）— {{ r.duty }}
                <NTag size="tiny" :type="r.right.startsWith('DECISION') ? 'error' : r.right.startsWith('INQUIRY') ? 'warning' : 'default'"
                      :bordered="false" style="margin-left: 6px">{{ r.right.split('：')[0] }}</NTag>
              </span>
            </div>
          </NCard>
        </NSpace>
      </NTabPane>
      <!-- 能力池 -->
      <NTabPane name="abilities" tab="能力池">
        <NSpace vertical>
          <NButton size="small" @click="loadAbilities" :loading="abilitiesLoading">刷新</NButton>
          <div v-if="abilitiesLoading && !abilities.length" class="loading-hint">正在加载工具面…</div>
          <NCard v-for="a in abilities" :key="a.id" size="small" :title="`${a.title} (${a.id})`">
            <div class="when">{{ a.whenToUse }}</div>
            <div v-for="t in a.tools" :key="t.name" class="tool-line">
              <NTag size="small" :bordered="false">{{ t.name }}</NTag>
              <span class="tool-desc">{{ t.description }}</span>
            </div>
          </NCard>
        </NSpace>
      </NTabPane>

      <!-- 心跳 -->
      <NTabPane name="heartbeat" tab="心跳">
        <NSpace vertical>
          <NButton size="small" @click="loadHeartbeat">刷新</NButton>
          <NCard v-if="heartbeat" size="small" title="节拍与最近报告">
            <div>下次窗口：{{ heartbeat.nextWindows }}</div>
            <div>执行中：{{ heartbeat.inFlight ? '是' : '否' }}</div>
            <div v-if="heartbeat.lastReport" class="report">
              {{ heartbeat.lastReport }}
            </div>
            <div v-if="heartbeat.scratchpad" class="scratch">📝 未竟笔记：{{ heartbeat.scratchpad }}</div>
          </NCard>
        </NSpace>
      </NTabPane>

      <!-- 任务表 -->
      <NTabPane name="scheduler" tab="任务表">
        <NSpace vertical>
          <NButton size="small" @click="loadScheduler">刷新</NButton>
          <NCard v-for="(st, name) in scheduler ?? {}" :key="name" size="small">
            <div class="task-row">
              <b>{{ name }}</b>
              <span class="task-status">{{ st }}</span>
              <NButton size="tiny" :loading="triggering === name" @click="trigger(String(name))">
                手动触发
              </NButton>
            </div>
          </NCard>
        </NSpace>
      </NTabPane>

      <!-- 长期记忆 -->
      <NTabPane name="memory" tab="长期记忆">
        <NSpace vertical>
          <NButton size="small" @click="loadMemory">刷新</NButton>
          <NCard v-if="memStats" size="small" title="存量与强化">
            <div>总计 {{ memStats.total }} 条（过期待清 {{ memStats.expiredPendingPurge }}）</div>
            <div class="byline">
              <NTag v-for="(n, t) in memStats.byType" :key="t" size="small" :bordered="false">
                {{ t }}: {{ n }}
              </NTag>
            </div>
            <div class="byline">
              <NTag v-for="(n, p) in memStats.byPrincipal" :key="p" size="small" type="info" :bordered="false">
                {{ p }}: {{ n }}
              </NTag>
            </div>
            <div class="hits-title">召回强化榜（hits）：</div>
            <div v-for="h in memTopHits" :key="h.key" class="hit-row">
              <NTag size="tiny" :bordered="false">{{ h.type }}</NTag>
              {{ h.key }} — {{ h.hits }} 次
            </div>
          </NCard>
        </NSpace>
      </NTabPane>

      <!-- 标定提案 -->
      <NTabPane name="proposals" tab="标定提案">
        <NSpace vertical>
          <NButton size="small" @click="loadProposals" :loading="proposalsLoading">刷新</NButton>
          <NCard v-for="p in proposals" :key="p.id" size="small"
            :title="`${p.knob}: ${p.current_value ?? '?'} → ${p.proposed_value}`">
            <div class="prop-meta">{{ p.strategy_id }} · {{ p.id }} · {{ p.status }}</div>
            <div v-if="p.hypothesis" class="prop-hypo">{{ p.hypothesis }}</div>
            <div v-if="parseMetrics(p.baseline_metrics)" class="prop-metrics">
              基线：{{ JSON.stringify(parseMetrics(p.baseline_metrics)) }}
            </div>
            <div v-if="parseMetrics(p.candidate_metrics)" class="prop-metrics">
              候选：{{ JSON.stringify(parseMetrics(p.candidate_metrics)) }}
            </div>
            <div v-if="p.status === 'proposed'" class="prop-actions">
              <NButton size="small" type="primary" @click="decideProposal(p.id, 'approved')">批准</NButton>
              <NButton size="small" type="warning" secondary @click="decideProposal(p.id, 'rejected')">
                拒绝
              </NButton>
            </div>
            <div v-else class="prop-decided">已裁定：{{ p.status }}</div>
          </NCard>
        </NSpace>
      </NTabPane>
      <!-- 数据健康 -->
      <NTabPane name="data" tab="数据健康">
        <NSpace vertical>
          <NButton size="small" @click="loadDataHealth" :loading="dataHealthLoading">刷新</NButton>
          <NCard v-if="dataHealth?.stats" size="small" title="采集与覆盖">
            <NSpace vertical size="small">
              <div>
                最新交易日：<NTag size="small" type="success">{{ dataHealth.stats.latestDate }}</NTag>
                已采集：<strong>{{ dataHealth.stats.collected }}</strong> / {{ dataHealth.stats.totalStocks }} 只
              </div>
              <div v-if="dataHealth.stats.fallback">
                第二锚点降级：
                <NTag size="small" :type="dataHealth.stats.fallback.sinaFallbackEnabled ? 'default' : 'warning'">
                  {{ dataHealth.stats.fallback.sinaFallbackEnabled ? '已启用' : '已关闭' }}
                </NTag>
                <span>本轮 {{ dataHealth.stats.fallback.sinaFallbackOk }} 只补齐 /
                  {{ dataHealth.stats.fallback.sinaFallbackRejected }} 只锚点校验拒绝</span>
              </div>
            </NSpace>
          </NCard>
          <NCard v-if="dataHealth?.readiness" size="small" title="数据就绪检查">
            <pre class="json-view">{{ JSON.stringify(dataHealth.readiness, null, 2) }}</pre>
          </NCard>
        </NSpace>
      </NTabPane>

      <!-- 容器装配（freeway 2.0.0 describe() API——元数据快照，无服务实例无配置值） -->
      <NTabPane name="runtime" tab="容器装配">
        <NSpace vertical>
          <NButton size="small" @click="loadRuntime" :loading="runtimeLoading">刷新</NButton>
          <NCard v-if="runtimeDesc" size="small"
            :title="`应用：${runtimeDesc.application} · 状态：${runtimeDesc.state}`">
            <div v-if="runtimeDesc.profiles?.length" class="byline">
              <NTag v-for="p in runtimeDesc.profiles" :key="p" size="small" :bordered="false">{{ p }}</NTag>
            </div>
            <div class="prop-meta">配置键名（不含值）：{{ Object.keys(runtimeDesc.configKeys ?? {}).length }} 个 ·
              绑定 {{ runtimeDesc.container?.bindings?.length ?? 0 }} 条 ·
              模块 {{ runtimeDesc.container?.modules?.length ?? 0 }} 个</div>
          </NCard>
          <NCard v-if="runtimeDesc" size="small" title="模块树">
            <div v-for="m in runtimeDesc.container?.modules ?? []" :key="m.type" class="prop-metrics">
              {{ m.name }} <span class="prop-hypo">({{ m.type }})</span>
            </div>
          </NCard>
          <NCard v-if="runtimeDesc" size="small" title="扩展点贡献（resolved order）">
            <div v-for="ext in runtimeDesc.container?.extensions ?? []" :key="ext.entryType" class="prop-metrics">
              <NTag size="small" type="info" :bordered="false">{{ ext.entryType }}</NTag>
              <span v-for="(c, i) in ext.contributions" :key="i" class="prop-hypo">
                {{ c.valueType?.split('.').pop() }}{{ c.id ? `#${c.id}` : '' }}</span>
            </div>
          </NCard>
          <NCard size="small" :title="`路由清单（${routes.length}）`">
            <div v-for="r in routes" :key="r.method + r.path" class="hit-row">
              <NTag size="tiny" :bordered="false">{{ r.method }}</NTag>
              {{ r.path }}
            </div>
          </NCard>
        </NSpace>
      </NTabPane>

    </NTabs>
  </div>
</template>

<style scoped>
.agent-view { max-width: 980px; margin: 0 auto; padding: 20px; }
.when { font-size: 12px; color: var(--text-2); margin-bottom: 10px; line-height: 1.65; }
.tool-line {
  display: flex; gap: 10px; align-items: flex-start;
  padding: 7px 0; border-top: 1px solid var(--border);
}
.tool-line:first-of-type { border-top: none; padding-top: 2px; }
.tool-line :deep(.n-tag) { flex-shrink: 0; font-family: ui-monospace, SFMono-Regular, monospace; }
.tool-desc { font-size: 12px; color: var(--text-2); line-height: 1.65; min-width: 0; word-break: break-word; }
.loading-hint { padding: 28px 0; text-align: center; font-size: 12px; color: var(--text-3); }
.report, .scratch { font-size: 13px; margin-top: 6px; white-space: pre-wrap; }
.task-row { display: flex; gap: 12px; align-items: center; }
.task-status { flex: 1; font-size: 12px; color: var(--text-3); }
.byline { display: flex; gap: 6px; flex-wrap: wrap; margin: 6px 0; }
.hits-title { font-size: 13px; margin-top: 8px; }
.hit-row { font-size: 12px; padding: 2px 0; display: flex; gap: 6px; align-items: center; }
.prop-meta { font-size: 12px; color: var(--text-3); }
.prop-hypo, .prop-metrics { font-size: 13px; margin: 4px 0; white-space: pre-wrap; }
.prop-actions { display: flex; gap: 8px; margin-top: 8px; }
.prop-decided { font-size: 12px; color: var(--text-3); margin-top: 8px; }
.json-view { font-size: 12px; max-height: 320px; overflow: auto; white-space: pre-wrap;
  background: var(--surface-2); padding: 8px; border-radius: 4px; margin: 0; }
</style>
