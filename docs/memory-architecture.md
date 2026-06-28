# freeway-agent 记忆与反思体系

> 让 AI 诊股从"一次性判断"进化到"持续学习的闭环"。
>
> 每次诊断不是终点 — 下次诊股时，系统会回顾上次的判断对错、分析师的预测是否
> 准确、从错误中提炼教训，并把所有经验注入到本轮决策中。

---

## 目录

1. [为什么需要记忆与反思](#1-为什么需要记忆与反思)
2. [整体架构](#2-整体架构)
3. [核心数据模型](#3-核心数据模型)
4. [两阶段反思流程](#4-两阶段反思流程)
5. [四大核心机制](#5-四大核心机制)
   - [5.1 分析师级记忆](#51-分析师级记忆-per-role-analyst-memory)
   - [5.2 置信度校准](#52-置信度校准-confidence-calibration)
   - [5.3 反思自我评估](#53-反思自我评估-reflection-self-assessment)
   - [5.4 自动批量反思](#54-自动批量反思-auto-batch-reflect)
6. [反思 Prompt 详解](#6-反思-prompt-详解)
7. [API 参考](#7-api-参考)
8. [前端记忆面板](#8-前端记忆面板)
9. [关键代码位置](#9-关键代码位置)
10. [配置说明](#10-配置说明)
11. [Bug 修复记录](#11-bug-修复记录)
12. [开发指南](#12-开发指南)

---

## 1. 为什么需要记忆与反思

传统的 LLM 诊股每次都是"从零开始"：即使上周刚分析过同一只股票，系统也不会
记得当时的判断和后续走势。这导致三个问题：

| 问题 | 表现 | 后果 |
|---|---|---|
| **无持续性** | 每次分析独立，不参考之前结论 | 前后矛盾，缺乏一致性 |
| **无反馈** | 不知道上次判断是对是错 | 错误反复，无法进化 |
| **无校准** | 置信度永远是 LLM 拍脑袋 | 过度自信或不足 |

**记忆与反思体系的目标：**

1. **记住** — 保存每次诊断的决策、分析师报告、推理过程
2. **验证** — 下次诊股时回看实际走势，对比判断对错
3. **学习** — LLM 生成结构化反思，提炼具体教训
4. **应用** — 将历史经验注入新一轮诊断的全流程

---

## 2. 整体架构

```
┌──────────────────────────────────────────────────────────────┐
│                     freeway-agent 诊股流程                      │
├──────────────────────────────────────────────────────────────┤
│                                                              │
│  诊断时 (Phase A)              诊断后 (Phase B)               │
│  ┌─────────────────────┐     ┌─────────────────────────┐     │
│  │ diagnose(code, mkt) │     │ 下次诊断同一股票        │     │
│  │   ↓                 │     │ POST /api/memory/{code} │     │
│  │ 7 analysts          │     │ 定时任务每天 06:00      │     │
│  │   ↓                 │     │   ↓                     │     │
│  │ Debate → Plan → PM  │     │ resolvePending()        │     │
│  │   ↓                 │     │   ↓                     │     │
│  │ markPending()       │     │ fetchPriceAtDate(决策日) │     │
│  │   ↓                 │     │ 计算 raw% + alpha%      │     │
│  │ ┌──────────────┐    │     │ generateReflection()    │     │
│  │ │ pending: true  │───┼──▶  │ self-assessment         │     │
│  │ │ reports[]     │    │     │   ↓                     │     │
│  │ │ reasoning     │    │     │ memory.resolve()        │     │
│  │ └──────────────┘    │     │ ┌────────────────┐      │     │
│  └─────────────────────┘     │ │ pending: false  │      │     │
│                               │ │ reflection: ""  │      │     │
│                               │ │ rawReturn: x%   │      │     │
│                               │ └────────────────┘      │     │
│                                    ↓                     │
│  ┌──────────────────────────────────────────────┐       │
│  │        下次诊断时注入 PM 上下文                │       │
│  │                                              │       │
│  │  · PastContext: 同股最多3条 + 跨股最多3条      │       │
│  │  · Calibration: 历史准确率/平均置信度/校准误差  │       │
│  │  · AnalystHistory: 每个 role 看到上次判断      │       │
│  └──────────────────────────────────────────────┘       │
│                                                              │
└──────────────────────────────────────────────────────────────┘
```

### 文件映射

```
~/.freeway-agent/
└── market/
    └── memory/              # 反思记忆 — 每股票一个JSON
        ├── 600519.json      # 贵州茅台
        ├── 000858.json      # 五粮液
        ├── AAPL.json        # Apple
        ├── TSLA.json        # Tesla
        ├── 00700.json       # 腾讯
        └── ...
        每个文件 1-2 KB，总大小通常 < 1 MB
        启动时全量加载到 ConcurrentHashMap，运行时 O(1) 访问
```

---

## 3. 核心数据模型

### PastEntry 记录

每个 JSON 文件对应 Java 中的 `DiagnosisMemory.PastEntry` 记录（13 个字段）：

```json
{
  "ticker": "600519",
  "market": "CN",
  "date": "2026-06-01",
  "decision": "BUY",
  "confidence": 75,
  "position": 30,
  "reasoning": "7份分析师报告摘要 + 多轮辩论 + 投资计划 + 交易方案 + 风险分析",
  "pending": false,
  "rawReturn": "+12.3%",
  "alphaReturn": "+5.1%",
  "holdingDays": "27d",
  "reflection": "方向判断: correct\n收益: raw +12.3% | alpha +5.1% | ...",
  "reports": "[{\"role\":\"market\",\"summary\":\"MACD金叉...\",\"sentiment\":\"bullish\"}, ...]"
}
```

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `ticker` | String | 是 | 规范化股票代码，如 `600519` / `AAPL` / `00700` |
| `market` | String | 是 | 市场：`CN` / `US` / `HK` |
| `date` | String | 是 | 诊断日期，格式 `YYYY-MM-DD` |
| `decision` | String | 是 | 决策：`BUY` / `OVERWEIGHT` / `HOLD` / `UNDERWEIGHT` / `SELL` |
| `confidence` | int | 是 | 置信度百分比 0-100 |
| `position` | int | 是 | 建议仓位百分比 0-100 |
| `reasoning` | String | 是 | 完整诊断推理（用来后续对比验证） |
| `pending` | bool | 是 | `true`=等待反思，`false`=已结算 |
| `rawReturn` | String | 否 | 实际涨跌幅，如 `"+12.3%"` |
| `alphaReturn` | String | 否 | 超额收益，如 `"+5.1%"` |
| `holdingDays` | String | 否 | 持仓天数，如 `"27d"` |
| `reflection` | String | 否 | LLM 生成的结构化反思文本 |
| `reports` | String | 否 | 7份分析师报告序列化为 JSON 数组 |

### 设计要点

- **`pending` 字段是核心状态机**：`true` → 新建，`false` → 已结算
- **`reports` 是 JSON 字符串**而非对象：保持文件简洁，只用一次反序列化
- **`reasoning` 可能很长**（>2000 chars）：序列化到 JSONL 时截断到 2000
- **每个 ticker 只存最新一条**：旧条目在 `markPending()` 时被覆盖，但之前的
  反思会快照到内存中的 `lastReflections` 侧表

---

## 4. 两阶段反思流程

### Phase A：诊断完成时存储

当一次诊断完成时，`AnalyseGraph.diagnose()` 或 `runGraph()` 调用
`memory.markPending(code, market, result)`：

```java
// 伪代码
void markPending(ticker, market, result) {
    // 1. 序列化 7 份分析师报告 → reportsJson
    reportsJson = JsonUtils.stringify(result.analystReports());

    // 2. 快照前次反思（为自我评估做准备）
    if (旧条目存在 && 已结算 && 有反思) {
        lastReflections.put(ticker, 旧条目的反思);
    }

    // 3. 写入磁盘
    write("market/memory/" + ticker + ".json", {pending: true, ...});

    // 4. 轮转：如果 resolved 条目超过 50 条，删最旧的
    rotate();
}
```

#### 轮转规则

- 只清理 **resolved**（`pending: false`）条目
- **Pending 条目永不清理**（哪怕超过 50 条）
- 按 `date` 排序，删最旧的
- 最大保留 50 条（通过 `MEMORY_MAX_ENTRIES` 环境变量配置）

### Phase B：下次诊断时结算

在每次诊断**正式运行前**（DAG 启动前），系统检查该股票是否有 pending 条目：

```java
// 在 runGraph() / diagnose() 开头：
memory.getPending(code).ifPresent(pending -> {
    resolvePending(code, market, pending);
});
```

`resolvePending()` 执行以下步骤：

```
① 解析决策日期：decisionDate = pending.date()
② 查决策日收盘价：fetchPriceAtDate(code, market, decisionDate)
   └─ 从 KlineStore 查 decisionDate 前后各 5 天，取最后一条
③ 查当前收盘价：fetchCurrentPrice(code, market)
   └─ 从 KlineStore 查最近 5 天，取最后一条
④ 计算涨跌幅：rawReturn = (priceNow - priceThen) / priceThen
⑤ 计算基准收益：
   ┌──────────┬──────────────┐
   │ 市场     │ 基准代码      │
   ├──────────┼──────────────┤
   │ US       │ SPY          │
   │ CN       │ 000300(沪深300)│
   │ HK       │ HSI(恒生指数)  │
   └──────────┴──────────────┘
   └─ 基准数据不可用时优雅降级返回 0
⑥ 计算超额收益：alphaReturn = rawReturn - benchmarkReturn
⑦ 计算持仓天数
⑧ LLM 生成反思：generateReflection(pending, rawReturn, alphaReturn, days, prevReflection)
   └─ 包含：逐条验证、教训提炼、自我评估、置信度调整建议
⑨ 保存结算结果：memory.resolve(code, outcome)
```

---

## 5. 四大核心机制

### 5.1 分析师级记忆 (Per-Role Analyst Memory)

#### 这是什么

诊断流程中有 7 个分析师角色（技术面、基本面、情绪、新闻、政策、解禁、游资）。
**分析师级记忆**让每个角色在下次诊股时，能看到自己**上次**的分析判断和实际结果。

#### 存储方式

在 `markPending()` 中，`DiagnosisResult.analystReports()`（7 份报告）被序列化为
JSON 数组存入 `reports` 字段：

```json
"reports": "[
  {\"role\":\"market\",\"summary\":\"MACD金叉，放量突破MA20...\",\"sentiment\":\"bullish\"},
  {\"role\":\"fundamentals\",\"summary\":\"PE 25处于行业中位...\",\"sentiment\":\"neutral\"},
  ...
]"
```

#### 注入时机

在 `runDataAnalyst()` 和 `runNewsDataAnalyst()` 两个核心分析师调用方法中，
context 构建完毕后，会调用 `memory.getAnalystContextForPrompt(code, role)`：

```java
// AnalyseGraph.java — 每次 analyst 运行前
if (memory != null) {
    String hist = memory.getAnalystContextForPrompt(code, role);
    if (!hist.isBlank()) context = hist + "\n\n---\n\n" + context;
}
```

#### 分析师收到的上下文

```text
【你上次的分析回顾】
上次分析 600519 (2026-06-01):
判断: MACD金叉、成交量放大、站上MA20...
情绪: bullish
实际收益: +12.3%
反思: 方向判断: correct ... 技术面信号领先基本面约2周...
请参考上次的判断结果, 做本次分析时保持一致性或修正错误。
```

#### 效果

- **一致性**：上次看多的分析师不会无故转空
- **纠错能力**：上次判断错误的分析师会看到误差，倾向于修正
- **长期学习**：多次诊断后，读者能观察到分析师观点的演变

### 5.2 置信度校准 (Confidence Calibration)

#### 这是什么

LLM 给出的置信度往往存在系统性偏差（过度自信是最常见的）。
置信度校准跟踪每个股票的历史判断准确率，在 PM 最终决策时提供校准依据。

#### 计算方式

`DiagnosisMemory.accuracyStats(ticker)` 计算：

```text
wins: 4, losses: 1, total: 5
accuracyRate: "80%"              ← 方向判断的正确比例
avgConfidence: "72%"             ← 历史平均置信度
calibrationError: "8%"           ← |accuracyRate - avgConfidence| = 8%
```

方向判断规则：
- `BUY` / `OVERWEIGHT` → `rawReturn > 0` 记为胜
- `SELL` / `UNDERWEIGHT` → `rawReturn < 0` 记为胜
- `HOLD` → 永远记为胜（中性立场）

#### 注入 PM

在 `finalDecide()` 中，校准上下文被拼入 prompt：

```text
历史决策校准 (积累 5 次):
准确率: 80% | 平均置信度: 72% | 校准误差: 8%
在过往 5 次决策中, 实际区间收益为正的比例为 80%。
请根据这一历史记录调整本次置信度, 避免过度自信或不足。
```

#### 效果

- 历史准确率 **80% + 平均置信度 72%** → PM 知道置信度略微保守
- 历史准确率 **60% + 平均置信度 85%** → PM 知道过度自信，应调低
- 校准误差越小，LLM 越信任自己的置信度输出

### 5.3 反思自我评估 (Reflection Self-Assessment)

#### 这是什么

每次反思不仅评价本次判断，还会回头看上次反思中提出的教训是否站得住脚。

#### 实现方式

`DiagnosisMemory` 维护一个 `lastReflections` 侧表
（`ConcurrentHashMap<String, String>`）：

```java
// markPending() 覆盖旧条目前快照
if (old != null && !old.pending() && old.reflection() != null) {
    lastReflections.put(key(ticker), old.reflection());
}

// resolve() 完成后也更新
if (outcome.reflection() != null) {
    lastReflections.put(key(ticker), outcome.reflection());
}
```

#### 反思 prompt 中的自我评估

```text
=== 上次反思回顾 ===
你对上一次诊断的反思如下:
方向判断: wrong ...
教训: 1. 不应在财报前建仓...

请评估: 上次反思中提到的教训在这次是否得到印证?
哪些判断对了, 哪些错了? 这次的新教训和上次的有何关联?
```

LLM 输出 `continuity` 字段：

```json
{
  "continuity": "延续上次对散户情绪的观察，进一步确认其反向指标特性"
}
```

#### 效果

- **连续性**：反思不是孤立的，而是形成一条学习曲线
- **验证**：上次说的"不应在财报前建仓" — 这次财报后验证了对错
- **进化**：教训从"避免 X"升级到"在 Y 条件下 X 是错的"

### 5.4 自动批量反思 (Auto Batch Reflect)

#### 这是什么

如果一只股票诊断后长期没有再诊股，pending 条目会保持 pending 状态。
定时任务每天早上 06:00 自动结算所有 pending 条目。

#### 实现

`AnalysisModule.java` 中的 RuntimeHook：

```java
b.contribute(RuntimeHook.class).add("auto.reflect", new RuntimeHook() {
    public void start(Container c) {
        exec.scheduleAtFixedRate(() -> {
            c.get(AnalyseGraph.class).resolveAllPending();
        }, minutesUntil(6, 0), 24 * 60, TimeUnit.MINUTES);
    }
});
```

#### `resolveAllPending()` 逻辑

```java
public void resolveAllPending() {
    for (var entry : memory.listEntries()) {
        if (!entry.pending()) continue;
        Market market = Market.valueOf(entry.market());
        resolvePending(entry.ticker(), market, entry);
    }
}
```

#### 触发方式

| 方式 | 时机 | 说明 |
|---|---|---|
| **自动触发** | 每次诊股同股票前 | `getPending(code).ifPresent(...)` |
| **定时批量** | 每天 06:00 | RuntimeHook `auto.reflect` |
| **手动触发** | 任意时刻 | `POST /api/memory/{code}/reflect` |

---

## 6. 反思 Prompt 详解

### 输入

`generateReflection()` 构建的 LLM 请求包含：

```text
You are a trading analyst reviewing your own past decision now that the outcome is known.
Produce a structured self-reflection as JSON:
{
  "verdict": "correct" or "wrong",
  "thesisBreakdown": "<bullet points: each analyst thesis vs what actually happened>",
  "lessons": "<1-2 concrete, specific lessons for next time>",
  "confidenceDelta": <integer -50 to +50>,
  "continuity": "<how this connects to previous reflection, or '' if first time>"
}
Stock: 600519 | Decision: BUY | Original confidence: 75%
Outcome after 27 days: raw +12.3% | alpha +5.1%

Original reasoning (thesis + analyst reports):
<reasoning 的前 500 字符>

=== 上次反思回顾 ===
你对上一次诊断的反思如下:
方向判断: wrong ...
教训: 1. 不应在财报前建仓...

请评估: 上次反思中提到的教训在这次是否得到印证?
哪些判断对了, 哪些错了? 这次的新教训和上次的有何关联?
```

### 输出

```json
{
  "verdict": "correct",
  "thesisBreakdown": "技术面(看多) v 股价突破MA20后持续上行\n基本面(看多) v Q2业绩超预期验证增长逻辑\n情绪(看空) x 散户悲观未影响上涨",
  "lessons": "1. 技术面信号领先基本面约2周，应更重视价格行为\n2. 散户情绪在强势行情中为反向指标",
  "confidenceDelta": 10,
  "continuity": "延续上次对散户情绪的观察，进一步确认其反向指标特性"
}
```

### 格式化后的反思文本

```text
方向判断: correct
收益: raw +12.3% | alpha +5.1% | 持仓 27天

=== 逐条验证 ===
技术面(看多) v 股价突破MA20后持续上行
基本面(看多) v Q2业绩超预期验证增长逻辑
情绪(看空) x 散户悲观未影响上涨

=== 教训 ===
1. 技术面信号领先基本面约2周，应更重视价格行为
2. 散户情绪在强势行情中为反向指标

置信度调整: +10 点

=== 与上次反思的关联 ===
延续上次对散户情绪的观察，进一步确认其反向指标特性
```

### 反思质量保障

| 字段 | 用途 | 检查方式 |
|---|---|---|
| `verdict` | 方向判断对错 | LLM 根据 rawReturn 和 decision 判定 |
| `thesisBreakdown` | 逐条验证分析师报告 | LLM 对比 reasoning 中的分析 vs 实际走势 |
| `lessons` | 具体可操作的教训 | 要求 "concrete, specific" |
| `confidenceDelta` | 置信度调整建议 | -50 到 +50 整数，用于下次 PM 参考 |
| `continuity` | 与上次反思的关联 | 只有在 `prevReflection` 不为空时才有 |

---

## 7. API 参考

### Memory API

| 方法 | 路径 | 功能 | 返回 |
|---|---|---|---|
| `GET` | `/api/memory` | 列出所有记忆条目 | `{count, entries: [...]}` |
| `GET` | `/api/memory/{code}` | 查看某股票反思记录 | 单条 PastEntry 的 JSON |
| `POST` | `/api/memory/{code}/reflect` | 手动触发反思 | `{message, rawReturn, alphaReturn, reflection}` |
| `DELETE` | `/api/memory/{code}` | 清除某股票的记忆 | `{message}` |

#### 示例

```bash
# 列出所有记忆
curl http://localhost:8080/api/memory

# 查看贵州茅台的反思
curl http://localhost:8080/api/memory/600519

# 手动触发反思（不需要再诊股）
curl -X POST http://localhost:8080/api/memory/600519/reflect

# 清除记忆
curl -X DELETE http://localhost:8080/api/memory/600519
```

#### 返回示例（`GET /api/memory/600519`）

```json
{
  "ticker": "600519",
  "market": "CN",
  "date": "2026-06-01",
  "decision": "BUY",
  "confidence": 75,
  "position": 30,
  "reasoning": "7份分析师报告摘要+多轮辩论+投资计划+交易方案+风险分析",
  "pending": false,
  "rawReturn": "+12.3%",
  "alphaReturn": "+5.1%",
  "holdingDays": "27d",
  "reflection": "方向判断: correct\n收益: raw +12.3% | alpha +5.1% | 持仓 27天\n\n=== 逐条验证 ===\n技术面(看多) v ...\n...",
  "reports": "[{\"role\":\"market\",\"summary\":\"MACD金叉，放量突破MA20...\",\"sentiment\":\"bullish\"},...]"
}
```

### 与现有 API 的交互

```text
诊断流程                     记忆系统交互
───────────                 ────────────
GET /api/analysis/600519 →  Phase B: resolvePending() → 结算上次
                             Phase A: markPending()   → 存储本次

POST /api/memory/600519/reflect → 仅触发 Phase B，不运行诊断

DELETE /api/memory/600519    → 清除数据，重置学习曲线
```

---

## 8. 前端记忆面板

### 位置

在 `App.vue` 的 "诊股历史" 卡片下方，新增了 "反思历史" 卡片。

### 功能

| 状态 | 显示 | 操作 |
|---|---|---|
| **pending** | 决策标签 + 日期 + 等待提示 + 反思按钮 | 点击按钮 → `POST /api/memory/{code}/reflect` |
| **已结算** | 决策标签 + 日期 + 实际收益 + Alpha + 展开按钮 | 展开后显示完整反思文本 |
| **无记录** | 卡片不显示 | — |

### 交互

- 点击 `selectStock(code)` 时自动调用 `fetchMemory(code)` 拉取反思记录
- pending 状态的「反思」按钮有 loading 状态，防止重复点击
- 反思文本默认收起，点击「展开反思」查看完整内容
- 收益正值红色（`#ef5350`），负值绿色（`#26a69a`）

### 实现

```typescript
// App.vue
const memoryEntry = ref<any>(null)
const reflectLoading = ref(false)

async function fetchMemory(code: string) {
    const r = await fetch(`/api/memory/${code}`)
    if (r.ok) memoryEntry.value = await r.json()
}

async function triggerReflect(code: string) {
    reflectLoading.value = true
    await fetch(`/api/memory/${code}/reflect`, { method: 'POST' })
    memoryEntry.value = await r.json()
    reflectLoading.value = false
}
```

---

## 9. 关键代码位置

| 类 | 文件 | 职责 |
|---|---|---|
| `DiagnosisMemory` | `freeway-agent-analysis/.../DiagnosisMemory.java` | 核心：两阶段存储/结算/查询/轮转 |
| `DiagnosisStore` | `freeway-agent-analysis/.../DiagnosisStore.java` | JSONL 诊断历史（用于前端展示） |
| `DiagnosisCheckpoint` | `freeway-agent-analysis/.../DiagnosisCheckpoint.java` | FlowContext 中断恢复 |
| `AnalyseGraph` | `freeway-agent-analysis/.../AnalyseGraph.java` | 诊断 DAG：调用 resolvePending/markPending |
| `AnalysisHandlers2` | `.../handler/AnalysisHandlers2.java` | Memory API 的 RouteHandler |
| `AnalysisModule` | `freeway-agent-analysis/.../AnalysisModule.java` | 注册路由 + RuntimeHook (auto.reflect) |
| `App.vue` | `freeway-agent-web/src/App.vue` | 前端反思面板 |

### 核心方法速查

```java
// DiagnosisMemory.java
markPending(ticker, market, result)      // Phase A: 存储
getPending(ticker)                       // 检查是否有 pending
resolve(ticker, outcome)                 // Phase B: 结算
getPastContextForPrompt(ticker)          // 单股票上下文 → PM
getPastContextFull(ticker)               // 同股+跨股上下文 → PM
getAnalystContextForPrompt(code, role)   // 分析师历史 → 每个 analyst
getCalibrationContext(code)              // 置信度校准 → PM
accuracyStats(ticker)                    // 历史准确率统计
getLastReflection(code)                  // 上次反思 → 自我评估
listEntries() / getEntry(code) / deleteEntry(code)  // API 查询

// AnalyseGraph.java
resolvePending(code, market, pending)    // Phase B 完整流程
resolveAllPending()                      // 批量结算所有 pending
generateReflection(e, raw, alpha, days, prevReflection)  // 反思生成
fetchPriceAtDate(code, market, date)     // K线按日期查价
fetchBenchmarkReturn(market, fromDate)   // 市场基准收益
```

---

## 10. 配置说明

| 配置项 | 环境变量 | 默认值 | 说明 |
|---|---|---|---|
| 记忆最大条目数 | `MEMORY_MAX_ENTRIES` | 50 | resolved 条目超过此数自动轮转 |
| 反思 LLM | — | fastLlm | 使用与分析师相同的快速模型 |
| 自动反思时间 | — | 06:00 每天 | 在 `AnalysisModule.java` 中硬编码 |

---

## 11. Bug 修复记录

### `fetchHistoricalPrice` 使用错误日期查 K 线

**发现时间：** 2026-06-28

**症状：** 所有反思的 `rawReturn` 都接近 0%。

**根因：** `resolvePending()` 中的 `fetchHistoricalPrice()` 使用了
`LocalDate.now()` 而非 `pending.date()` 来查询 K 线收盘价：

```java
// 旧代码（错误）
var bars = klineRepo.query(code, market,
    LocalDate.now().minusDays(120), LocalDate.now());
// 结果：永远返回 "今日 vs 今日"，rawReturn ≈ 0%
```

这意味着：
- 决策日 `BUY` 价格 100 元
- 当前价格 112 元（涨了 12%）
- 但 `priceThen` = `priceNow` = 112 元
- rawReturn = (112-112)/112 = 0%

**修复：**

```java
// 新代码（正确）
private BigDecimal fetchPriceAtDate(String code, Market market, LocalDate date) {
    var bars = klineRepo.query(code, market, date.minusDays(5), date.plusDays(1));
    return !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null;
}
```

同时修复了三个连带问题：
1. **CN/HK 无基准 alpha** — 增加 沪深300 / 恒生指数 支持
2. **US 基准 SPY 也用了错误日期** — 统一改为 `fetchPriceAtDate`
3. **重复逻辑** — US 单独算基准 → 统一 `fetchBenchmarkReturn()` 方法

**影响范围：** 此 bug 修复前生成的所有反思数据都基于错误的收益计算。
修复后新生成的反思数据正确。建议在修复后对重要的 pending 条目手动触发反思。

---

## 12. 开发指南

### 添加新的分析师角色

如果你要添加第 8 个分析师：

1. 在 `AnalyseGraph.resolveTask()` 中添加节点
2. 分析师 prompt 会自动收到 `getAnalystContextForPrompt(code, role)` 的历史
3. 确保 `DiagnosisResult.analystReports()` 包含新角色的报告
4. 前端 `roleLabel()` 函数中添加显示名称

### 调整反思 prompt

修改 `AnalyseGraph.generateReflection()` 中的 prompt 模板。
注意保持 JSON 格式的 `response_format` 要求。

### 添加新的校准维度

在 `DiagnosisMemory.accuracyStats()` 中添加新统计，
在 `getCalibrationContext()` 中格式化输出。

### 修改轮转策略

调整 `DiagnosisMemory.rotate()` 中的 `maxEntries` 阈值，
或通过 `MEMORY_MAX_ENTRIES` 环境变量配置。

### 调试技巧

```bash
# 查看某股票当前记忆
curl http://localhost:8080/api/memory/600519 | jq .

# 手动触发反思
curl -X POST http://localhost:8080/api/memory/600519/reflect | jq .

# 清除记忆后重新诊断（清空学习曲线）
curl -X DELETE http://localhost:8080/api/memory/600519

# 查看所有记忆条目数和状态
curl http://localhost:8080/api/memory | jq '.entries | group_by(.pending) | map({status: .[0].pending, count: length})'

# 查看诊断历史
curl "http://localhost:8080/api/analysis/600519/history?limit=10"
```

---

> **设计原则**
>
> 1. **文件即数据库** — 不用专门的存储系统，JSON 文件就够了
> 2. **两阶段分离** — 诊断时不阻塞等待收益揭晓
> 3. **分析师独立记忆** — 每个角色有自己的学习曲线
> 4. **优雅降级** — 基准数据不可用、反思生成失败，都不阻断主流程
> 5. **自我审视** — 不只记录"发生了什么"，还要反思"为什么"和"下次怎么做"
