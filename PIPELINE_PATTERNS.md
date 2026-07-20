# Pipeline Patterns & Lessons Learned

## 1. KEY 常量范式

**原则**: 常量名 = 值的大写化。冗余词同时从名和值中去掉。

```
正确: LLM_ROLE = "llm_role"       (LLM前缀已表达领域，不叠加ANALYST)
       PHILOSOPHY_CTX = "philosophy_ctx"  (缩写保持一致)
       TRADER_PLAN = "trader_plan" (与TRADER_ENTRY_METHOD统一前缀)

错误: LLM_ANALYST_ROLE = "llm_role"        (名有ANALYST值没有)
       DATA_QUALITY_SUMMARY = "data_quality_summary" (DATA_冗余)
       TRADING_PLAN = "trading_plan"        (与TRADER_*不一致)
       ERROR_MANAGER = "manager_error"       (error前缀 vs 后缀不统一)
```

**动态key**: `KEY.summary(node)` / `KEY.sentiment(node)` 统一 `_summary`/`_sentiment` 后缀约定，NodeOutput 和 DiagnosisCheckpoint 共用。

**禁止**: FlowContext 裸字符串。所有读写必须走 KEY 常量或 KEY 动态方法。

## 2. DAG v2: Links 决定一切

v2 JSON DAG 的 nodes 定义顺序**不决定执行顺序**。执行顺序由 links 的拓扑决定。

**教训**: 看 DAG 顺序必须逐条追踪 links。不能凭节点在 JSON 里的位置猜测。

**实际执行顺序** (stock-diagnosis.json):
```
collect → 7analysts(parallel) → quality_gate → manager → assumptions
→ 3辩论回合 → neutral_debate+observer(parallel)
→ catalyst → plan → trader
→ 2风险辩论回合 → completeness → pm
```

## 3. FlowContext 旁路反模式

**模式**: 值写入了 `ctx.put(KEY.X, value)`，但下游读 `this.field` 而非 `ctx.getAs(KEY.X)`。

**唯一实例**: `philosophy` 字段。runGraph() 正确把 override 后的哲学写入 FlowContext，但 makePlan() 和 finalDecide() 绕过 FlowContext 直接用 `this.philosophy`。导致前端切换哲学无效。

**修复**: 改为 `ctx.getOrDefault(KEY.PHILOSOPHY_CTX, philosophy.toContext())`。

**审查清单**: 任何同时存在于实例字段和 FlowContext key 的值，检查下游读法。

## 4. 投资哲学：独立分析 + 真实加权

**核心结论**: 哲学不应注入分析师 prompt（会破坏多视角多样性），应作用于合成层。

**三层架构**:
1. **分析师层** — 哲学无关，保持独立视角
2. **Manager 层** — 根据 philosophy.analystWeights 真实加权综合
3. **PM 层** — 哲学作为硬约束，双层防护：
   - **Prompt 引导**：LLM 指令要求遵守单票上限/决策风格/持仓周期
   - **Code 安全帽**：`finalDecide()` 读取 `maxPositionPct`，LLM 输出超限时 clamp + WARN 日志

**PEG 专项**: GARP 哲学的核心指标。在 PhilosophyProfile.coreBelief 定义公式和五档标准（≤0.5/0.5~1/1~1.5/>1.5/低增速），FundamentalsAnalyst 提示词要求输出 peg 数值字段。

## 5. DAG 并行 Bug

**根因**: FlowModule 创建 FlowDriverDefault 时传 null executor。FlowEngineImpl 检测 executor==null 时回退到顺序执行。

**修复**: contribute 带 virtual-thread executor 的 FlowDriver 覆盖默认:
```java
b.contribute(FlowDriver.class).add("default",
    new FlowDriverDefault(null, Executors.newVirtualThreadPerTaskExecutor()));
```

**影响节点**: 7分析师(fork→join)、neutral_debate+observer(post_debate_fork→join)。

## 6. 错误 Key 读写一致性

**DiagnosisInterceptor 读**: `"error_" + nodeId`
**各节点写**: `KEY.ERROR_*` 常量

必须保证 `"error_" + nodeId == KEY.ERROR_*`。当节点ID改名时(如 quality_gate→ERROR_QUALITY_GATE)，KEY常量必须同步。

**教训**: 节点ID是DAG的source of truth，KEY常量必须跟随。

## 7. Prompt 中的 % 转义

**Bug**: `.formatted()` 调用的 prompt 文本中如果有字面量 `%`（如 `15%`、`30%`），会被当作格式占位符抛出 UnknownFormatConversionException。

**修复**: 字面量 `%` 在 formatted 字符串中必须写成 `%%`。普通字符串拼接中的 `%` 不需要转义。

**审查**: 所有 `.formatted()` 调用的多行文本块，grep `%[^sdf]` 检查 stray %。

## 8. NodeOutput 命名约定

**Bug**: BullBearDebate 用 `side + "-" + round` 产生中划线 key（如 `bull-0`），但 JSON DAG 节点 ID 用下划线（`bull_0`）。DiagnosisInterceptor 读 nodeId 对应的 summary/sentiment 时 key 不一致导致 SSE 无输出。

**修复**: 所有 dagNode 必须用下划线 + 轮次编号，与 JSON 节点 ID 一致：
```java
String dagNode = side + "_" + round;  // "bull_0", 不是 "bull-0"
```

## 9. 完整性校验设计

**CompletenessGate**: 在 PM 之前运行，检查所有管线输出是否齐备。

**关键**: 用 `prePmKeys()` 而非 `savedKeys()`——PM 自己的输出不应该在被检查集合中（completeness 跑在 PM 前面）。

**savedKeys()**: 全量 key 清单，用于 checkpoint 持久化。
**prePmKeys()**: savedKeys() 减去 PM 输出 key，用于完整性校验。

## 10. 前端架构约定

- **进度时间线**: 按 DAG links 拓扑顺序排列 stageGroups
- **诊股报告**: 按倒序排列（结论在上，证据在下）——风险辩论→交易方案→投资计划→辩论→分析师报告
- **健康状态**: 一行小圆点，inline 在 market tabs 后面。绿色=可用，红色=不可用。过滤 empty 占位标记
- **日间模式**: warmLight override Naive UI lightTheme，主色暖琥珀 #D4850A，字体用纯黑系 #1a1a1a
