# InvestStyle-Aware Memory System — 改造方案

> 让记忆系统感知投资风格，避免不同风格之间的决策数据相互污染。

## 命名约定

| 维度 | 旧 (philosophy) | 新 (investStyle) |
|------|----------------|-------------------|
| Java 类 | `PhilosophyProfile` | `InvestStyleProfile` |
| 字段/变量 | `philosophy` / `phil` | `investStyle` |
| KEY 常量 | `PHILOSOPHY_CTX` / `PHILOSOPHY_ID` | `INVEST_STYLE_CTX` / `INVEST_STYLE_ID` |
| 环境变量 | `AGENT_PHILOSOPHY` | `AGENT_INVEST_STYLE` |
| URL 参数 | `?philosophy=` | `?investStyle=` |
| 文件名 | `{TICKER}_{PHILOSOPHY}.json` | `{TICKER}_{INVESTSTYLE}.json` |
| 前端变量 | `diagPhil` / `philOptions` | `investStyle` / `investStyleOptions` |
| PastEntry 字段 | `philosophy` | `investStyle` |

文件名值用 camelCase（`600519_momentum.json`），不用全大写。

## 问题背景

`PIPELINE_PATTERNS.md` §4 确立了投资风格三层架构：分析师层风格无关 → Manager 层加权 → PM 层硬约束。但记忆系统在此架构之前建立，key 只有 ticker 一个维度。用户可以用 4 种不同风格诊股（momentum / value / garp / quant），每种产出不同的仓位、置信度、交易方案。记忆系统把不同风格的决策混在一起，导致：

1. 校准统计把 momentum 的激进决策和 value 的保守决策混合计算
2. 反思连续性在风格边界上断裂（"应该更快止损" vs "伟大公司不需要止损"）
3. `?investStyle=xxx` override 会静默覆盖同一 ticker 的历史

## 设计决策

**A. 分析师记忆不变** — `getAnalystContextForPrompt()` 仍按 ticker 查找（不按风格过滤）。分析师本身是风格无关的，只需要知道"上次我预测了什么，实际发生了什么"。但会标注当时使用的风格。

**B. PM 记忆按风格过滤** — `getPastContextForPrompt/Full/CalibrationContext` 按当前风格过滤。同风格优先，跨风格降级为 tagged reference。

**C. 文件命名变更** — 从 `{TICKER}.json` → `{TICKER}_{INVESTSTYLE}.json`。旧文件自动迁移为 `value`。

---

## 一、数据模型变更

### 1.1 PastEntry 新增 investStyle 字段

```diff
  public record PastEntry(
-     String ticker, String market, String date, String decision,
+     String ticker, String investStyle, String market, String date, String decision,
      int confidence, int position, String reasoning,
      boolean pending, String rawReturn, String alphaReturn, String holdingDays,
      String reflection, String reportsJson
  ) {}
```

### 1.2 KEY 常量

```java
// KEY.java — 新增
public static final String INVEST_STYLE_ID = "invest_style_id";
// 已有不变
public static final String INVEST_STYLE_CTX = "invest_style_ctx";  // 原 PHILOSOPHY_CTX，值不变
```

---

## 二、DiagnosisMemory.java — 核心变更

### 2.1 key() 改为支持风格维度

```java
private static String key(String ticker, String investStyle) {
    return ticker.toUpperCase()
        + (investStyle != null && !investStyle.isBlank() ? "_" + investStyle : "");
}
```

### 2.2 已知风格集合（用于文件名解析）

```java
private static final Set<String> KNOWN_INVEST_STYLES =
    Set.of("momentum", "value", "garp", "quant");
```

### 2.3 lastReflections 改为 ticker+investStyle 维度

```java
// 旧: key(ticker) → reflection
// 新: key(ticker, investStyle) → reflection
private final Map<String, String> lastReflections = new ConcurrentHashMap<>();
```

### 2.4 方法签名变更清单

| 方法 | 旧签名 | 新签名 |
|------|--------|--------|
| `markPending` | `(ticker, market, result)` | `(ticker, investStyle, market, result)` |
| `resolve` | `(ticker, outcome)` | `(ticker, investStyle, outcome)` |
| `getPending` | `(ticker)` → `Optional<PastEntry>` | 不变（遍历所有风格找 pending） |
| `getEntry` | `(ticker)` → `PastEntry` | 新增 `(ticker, investStyle)` 重载 |
| `deleteEntry` | `(ticker)` → `boolean` | 新增 `(ticker, investStyle)` 重载 |
| `listEntries` | `()` → `List<PastEntry>` | 新增 `(ticker)` 重载（按 ticker 查所有风格） |

### 2.5 记忆注入方法 — 按风格过滤

#### getPastContextForPrompt(ticker, investStyle)

```
同风格匹配 → 直接返回
跨风格匹配 → 返回但标注 "(投资风格: momentum)"
无匹配     → 空字符串
pending     → 仍返回 pending 提示
```

#### getPastContextFull(ticker, investStyle)

四层优先级（从高到低）：
1. **同股同风格** — 最多 3 条，无额外标注
2. **同股异风格** — 最多 2 条，标注 `[投资风格: xxx]`
3. **跨股同风格** — 最多 2 条，标注 ticker
4. **跨股异风格** — 最多 1 条，标注 ticker + 风格

#### getCalibrationContext(ticker, investStyle)

按风格过滤 accuracyStats：wins / losses / accuracyRate / avgConfidence / calibrationError 只在同风格条目上计算。

#### getAnalystContextForPrompt(ticker, role)

**不变**（按 ticker 查找，不按风格过滤），但输出中增加风格标注：

```text
【你上次的分析回顾】(当时投资风格: 趋势动量)
上次分析 600519 (2026-06-01):
判断: MACD金叉，放量突破MA20...
情绪: bullish
实际收益: +12.3%
反思: 方向判断: correct ...
请参考上次的判断结果, 做本次分析时保持一致性或修正错误。
```

### 2.6 文件 I/O

#### save() / loadAll()

- 文件名：`{TICKER}_{INVESTSTYLE}.json`
- JSON 序列化增加 `"investStyle"` 字段
- `loadAll()` 解析文件名：`{TICKER}_{STYLE}.json` → ticker + investStyle；`{TICKER}.json` → legacy（investStyle=null）

#### rotate()

- 删除文件时使用风格感知的文件名

### 2.7 迁移策略

构造函数中 `loadAll()` 之后调用 `migrateLegacyFiles()`：

1. 扫描 `{TICKER}.json`（不含 `_` 分隔符）
2. 读取 JSON，设置 `investStyle: "value"`
3. 写入 `{TICKER}_value.json`
4. 删除旧文件

---

## 三、AnalyseGraph.java — 风格贯通

### 3.1 runGraph() (line 687-730)

```diff
  ctx.put(KEY.INVEST_STYLE_CTX, activeStyle.toContext());
+ ctx.put(KEY.INVEST_STYLE_ID, activeStyle.id());

- memory.getPending(code).ifPresent(pending -> resolvePending(code, market, pending));
+ memory.getPending(code).ifPresent(pending ->
+     resolvePending(code, market, pending, activeStyle.id()));

- memory.markPending(code, market, result);
+ memory.markPending(code, activeStyle.id(), market, result);
```

### 3.2 resolvePending()

新重载：`resolvePending(code, market, pending, investStyle)`
- `getLastReflection(code, investStyle)` — 同风格连续性
- `generateReflection()` — 传入风格上下文
- `memory.resolve(code, investStyle, outcome)` — 风格感知存储

### 3.3 buildFinalDecisionInput() (line 420-454)

```diff
- appendContext(full, memory.getPastContextForPrompt(ctx.getAs(KEY.CODE)));
- appendContext(full, memory.getPastContextFull(ctx.getAs(KEY.CODE)));
- appendContext(full, memory.getCalibrationContext(ctx.getAs(KEY.CODE)));
+ String investStyle = ctx.getOrDefault(KEY.INVEST_STYLE_ID, "value");
+ appendContext(full, memory.getPastContextForPrompt(code, investStyle));
+ appendContext(full, memory.getPastContextFull(code, investStyle));
+ appendContext(full, memory.getCalibrationContext(code, investStyle));
```

### 3.4 generateReflection()

```diff
- private String generateReflection(PastEntry e, double raw, double alpha,
-     int days, String prevReflection) {
+ private String generateReflection(PastEntry e, double raw, double alpha,
+     int days, String prevReflection, String investStyle) {
```

LLM prompt 增加风格上下文：
```text
Invest style at time of decision: momentum
...
```

### 3.5 resolveAllPending()

```diff
- resolvePending(entry.ticker(), market, entry);
+ resolvePending(entry.ticker(), market, entry, entry.investStyle());
```

---

## 四、InvestStyleProfile.java — 类重命名

`PhilosophyProfile` → `InvestStyleProfile`，所有引用处同步更新：
- `AnalyseGraph.java`: 字段 `philosophy` → `investStyle`，变量 `activePhil` → `activeStyle`
- `PhilosophyProfile.of(id)` → `InvestStyleProfile.of(id)`
- `PhilosophyProfile.defaultProfile()` → `InvestStyleProfile.defaultProfile()`
- 环境变量 `AGENT_PHILOSOPHY` → `AGENT_INVEST_STYLE`

---

## 五、API Handler 变更

### 5.1 AnalysisDiagnosisSupport.java（US/HK 市场）

```diff
+ String investStyle = queryParam(ctx, "investStyle");
- if ("light".equals(mode)) result = graph.diagnoseLight(ticker, market, listener);
+ if ("light".equals(mode)) result = graph.diagnoseLight(ticker, market, listener, investStyle);
- else result = graph.diagnose(ticker, market, listener);
+ else result = graph.diagnose(ticker, market, listener, investStyle);
```

同样更新 `runDiagnosis()`。

### 5.2 AnalysisMemoryHandlers.java

| Handler | 变更 |
|---------|------|
| MemoryList | 响应增加 `investStyle` 字段 |
| MemoryGet | 接受 `?investStyle=` 参数 |
| MemoryReflect | 接受 `?investStyle=` 参数，传给 resolvePending |
| MemoryDelete | 接受 `?investStyle=` 参数 |

### 5.3 AnalysisCnTrendHandlers.java

```diff
- var result = graph.diagnose(code, market);
+ String investStyle = queryParam(ctx, "investStyle");
+ var result = graph.diagnose(code, market, null, investStyle);
- String prevCtx = memory.getPastContextForPrompt(code);
+ String prevCtx = memory.getPastContextForPrompt(code, investStyle);
```

---

## 六、前端变更（App.vue + market.ts）

### 6.1 变量重命名

```typescript
// 旧 → 新
diagPhil → investStyle
philOptions → investStyleOptions
```

### 6.2 fetchMemory() 传风格参数

```typescript
async function fetchMemory(code: string) {
    const styleParam = investStyle.value ? `?investStyle=${investStyle.value}` : '';
    const r = await fetch(`/api/memory/${code}${styleParam}`)
    // ...
}
```

### 6.3 triggerReflect() 同理

### 6.4 风格切换时刷新记忆

```typescript
watch(investStyle, () => {
    if (selectedCode.value) fetchMemory(selectedCode.value)
})
```

### 6.5 反思面板显示风格标签

```html
<span v-if="memoryEntry.investStyle" class="reflection-style">
    {{ investStyleLabel(memoryEntry.investStyle) }}
</span>
```

```typescript
function investStyleLabel(s: string) {
    return ({ momentum: '趋势', value: '价投', garp: '成长', quant: '量化' } as any)[s] || s
}
```

---

## 七、变更文件总览

| 文件 | 变更性质 |
|------|---------|
| `KEY.java` | +1 常量 `INVEST_STYLE_ID`；`PHILOSOPHY_CTX` → `INVEST_STYLE_CTX`（值不变） |
| `InvestStyleProfile.java` | 类重命名（原 `PhilosophyProfile.java`）；内部字段/方法全量改名 |
| `DiagnosisMemory.java` | PastEntry +1 字段 `investStyle`；所有方法加风格重载；文件命名变更为 `{TICKER}_{INVESTSTYLE}.json`；迁移逻辑 |
| `AnalyseGraph.java` | runGraph/resolvePending/generateReflection/buildFinalDecisionInput 全部传入风格；`philosophy`/`activePhil` → `investStyle`/`activeStyle` |
| `AnalysisDiagnosisSupport.java` | US/HK handler 提取 `?investStyle=` |
| `AnalysisMemoryHandlers.java` | 4 个 handler 接受 `?investStyle=` |
| `AnalysisCnDiagnosisHandlers.java` | `?philosophy=` → `?investStyle=` |
| `AnalysisCnTrendHandlers.java` | trend handler 传入 investStyle |
| `App.vue` | fetchMemory/triggerReflect 传 investStyle；watch 风格切换；显示风格标签 |
| `market.ts` | `diagPhil` → `investStyle`；URL 参数更名 |

---

## 八、验证方案

1. **编译通过**: `mvn -pl freeway-agent-data compile`
2. **迁移验证**: 创建旧格式 `600519.json` → 重启 → 验证自动重命名为 `600519_value.json`
3. **风格隔离**: 对同一 ticker 用不同风格各诊股一次 → 验证两个独立文件
4. **跨风格回退**: 用风格 C 查看风格 A 的记忆 → 应返回带标注的结果
5. **反思连续性**: 同一风格下诊断两次 → 验证连续性在风格内
6. **前端**: 切换风格下拉框 → 验证记忆面板刷新
