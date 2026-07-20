# Freeway 1.3.1 Marker 机制 + LangGraph 参照：Agent DAG 优化分析

> 分析日期：2026-07-02
> 背景：Freeway 升级 1.2.2 → 1.3.1，引入 FlowMarker、FlowInterceptor、v2 GraphSpec 等新机制。
> 参照：LangGraph (LangChain) 的节点建模、条件路由、状态管理、流式输出模式。

## 一、Freeway 1.3.1 Flow 模块新增能力

| 新增 | 作用 | 对标 LangGraph |
|---|---|---|
| **`FlowMarker`** | 可重复注解，声明 handler 的能力标签，DAG 通过 `!markerName` 引用，引擎按 "包含全部标记 → 最多标记胜出" 匹配 | 无直接对应，类似 DI 的 `@Qualifier` |
| **`FlowMarkerIndex`** | 反向索引，运行时解析 `!marker` → 最佳 `TaskComponent`，支持 `containsAll` 匹配 + 特异性决胜 | — |
| **`FlowInterceptor`** | 两层拦截：`interceptFlow()` 环绕整个 eval；`onNodeStart/onNodeEnd()` 每节点生命周期 | `astream_events()` / streaming modes |
| **`GraphSpec2` (v2)** | 规范化图定义 API：nodes+links 显式分离、BFS 校验可达性、meta 元数据、JSON 导入导出、PlantUML 可视化 | `StateGraph` |
| **`Node`** | 富运行时节点模型：`metas`、`when` 条件、`task` 描述、`prevNodes/nextNodes` 图遍历、`getMetaAs*` 类型安全读取 | `NodeSpec` |
| **`NodeType`** | `START`、`END`、`ACTIVITY`、`EXCLUSIVE`(条件分支)、`INCLUSIVE`(多路分支)、`PARALLEL`、`LOOP` | `add_conditional_edges()`、subgraph loop |
| **`FlowContext.trace()` / `FlowTrace`** | 内置追踪，记录每个节点的执行记录 | checkpointing / tracing |
| **条件组件 (`when`)** | 节点和边上可挂 `ConditionComponent`，运行时决定是否跳过/走哪条边 | `Command` + conditional routing |
| **`FlowOptions`** | 执行选项（steps 步数限制等） | `config: {"recursion_limit": N}` |
| **PlantUML 原生支持** | `graph.toPlantuml()` 直接生成活动图 | `draw_mermaid_png()` |

### FlowMarker 匹配机制

```
Node task: "!channel:notification !priority:high"
                    ↓ 引擎解析出 required markers = {channel:notification, priority:high}
                    ↓ FlowMarkerIndex.resolve(required)
                    ↓ 在所有已注册的 handler 中找 markers ⊇ required 的
                    ↓ 多个匹配时 → 取 markers 数量最多的（最具体）
                    ↓ 相等时 → 抛异常（歧义）
```

### FlowInterceptor 生命周期

```
eval(graph, context)
  └→ FlowInvocation.invoke()
       ├→ onNodeStart(ctx, collect) → [collect 执行] → onNodeEnd(ctx, collect)
       ├→ onNodeStart(ctx, marketAnalyst) ┐
       ├→ onNodeStart(ctx, fundamentalsAnalyst) ├ 并行
       ├→ ...                               ┘
       └→ onNodeStart(ctx, pm) → [pm 执行] → onNodeEnd(ctx, pm)
```

---

## 二、当前 Agent DAG 的核心问题

```
当前架构：23个硬编码节点 → 单一大图 → 手动事件发射 → 两套 buildGraph(light/full)
```

### 问题 1：横切关注点散落

8 个 analyst + manager + debate + plan + trader + pm — 每个节点内部都要手动调用 `emit(ctx, "nodeId", "start", msg)`。这是 ~12 个文件中的 ~30 处重复样板代码。节点实现的职责混杂：既要做业务分析，又要管理 SSE 进度事件。

### 问题 2：light/medium/full 三套模式，代码重复

`buildAnalysisGraph(boolean light)` 生成两种图结构；`buildResult(ctx, mode)` 判断 `isLight/isFull` 来决定取哪些字段。同一段逻辑在两套代码路径中分别维护。`diagnoseMedium` 方法甚至在新版中被移除，但 `AnalysisHandlers2` 仍在调用。

### 问题 3：状态管理是裸 `Map<String, Object>`

`FlowContext` 中通过 `KEY.java` 常量存取数据：`ctx.put(KEY.DECISION, "BUY")`。无类型安全、无 schema、调试困难。中间状态的生命周期不清晰——哪些字段在哪个节点产出、哪些节点消费，全靠阅读代码推断。

### 问题 4：checkpoint 机制脆弱

`DiagnosisCheckpoint` 手动序列化/反序列化，只能保存 `String/Number/Boolean`，复杂对象会丢失。`SAVED_KEYS` 白名单需要与 `KEY.java` 同步维护。

### 问题 5：taskRegistry 手动维护

`registerTaskRegistry()` 中 ~15 行 `registerTask("marketAnalyst", ...)` 样板代码。新增分析角色需要改两处（registry + DAG 结构）。`resolveTask(String name)` 做简单的 `@` 前缀剥离和 map 查找。

---

## 三、优化方案（按投入产出比排序）

---

### Tier 1 — 立即见效（低投入，高回报）

#### ① FlowInterceptor 替代手动事件发射

**这是最大单点收益的改动。** 所有 analyst/manager/debate 节点的事件发射逻辑可以**全部删除**，替换为一个中心化的 interceptor。

**当前**（分散在 12+ 文件中）：
```java
private void emitStart(FlowContext ctx) { ... }
private void emitDone(FlowContext ctx, String summary, String sentiment) { ... }
```

**优化后**（一个文件，一个类）：
```java
public class DiagnosisInterceptor implements FlowInterceptor {
    @Override
    public void onNodeStart(FlowContext ctx, Node node) {
        var listener = ctx.<DiagnosisEvent.Listener>getAs(KEY.LISTENER);
        if (listener == null) return;
        listener.onEvent(DiagnosisEvent.node(
            node.getId(), "start",
            node.getTitle() != null ? node.getTitle() : node.getId(),
            null, progressOf(node)));
    }

    @Override
    public void onNodeEnd(FlowContext ctx, Node node) {
        String output = NodeOutput.output(ctx, node.getId());
        String sentiment = NodeOutput.sentiment(ctx, node.getId());
        var listener = ctx.<DiagnosisEvent.Listener>getAs(KEY.LISTENER);
        if (listener != null) {
            listener.onEvent(DiagnosisEvent.node(
                node.getId(), "done", node.getTitle(),
                output, sentiment, progressOf(node)));
        }
    }
}
```

**收益**：
- 移除 ~30 处 `emit()` 调用（~150 行删除）
- 新增 ~60 行（1 个文件）
- 节点实现从 "业务逻辑 + 事件发射" 变成纯粹的 "业务逻辑"
- 节点元数据（label、phase）通过 `Node.title` 和 `Node.meta` 声明，而非硬编码在 `NodeEmitter.NODE_PROGRESS` 中
- SSE streaming 和节点实现彻底解耦

#### ② 迁移到 v2 GraphSpec

当前的 v1 API 完全可用，但 v2 提供了更好的错误诊断和工具链。

**当前 v1**：
```java
Graph.create("stock-diagnosis", spec -> {
    spec.addActivity("marketAnalyst").task("@marketAnalyst").linkAdd("join");
});
```

**v2 优化**（更清晰的链式 API + meta 承载元数据）：
```java
GraphSpec2.create("stock-diagnosis", "AI诊股DAG", spec -> {
    spec.addStart("s").linkAdd("collect");
    spec.addActivity("collect").task("@collect").linkAdd("fork");
    var fork = spec.addParallel("fork").metaPut("phase", "analysts");
    for (var a : AnalystRegistry.ALL) {
        fork.linkAdd(a.role());
        spec.addActivity(a.role())
            .title(a.label())           // 中文标签：技术、基本面、情绪...
            .metaPut("phase", "analyst")
            .metaPut("role", a.role())
            .task("@" + a.role())
            .linkAdd("join");
    }
    spec.addParallel("join").linkAdd("quality_gate");
    spec.addActivity("quality_gate")
        .title("质量门")
        .metaPut("phase", "review")
        .task("@quality_gate")
        .linkAdd("assumptions");
    // ...
}).create();
```

**收益**：
- `node.title` 直接承载中文标签 → `NodeEmitter.NODE_PROGRESS` 映射表可以移入 DAG 定义
- `node.meta` 承载 phase/role 等分组信息 → 前端进度分组逻辑可以从 meta 读取
- v2 的 BFS 校验在构建期就能发现断链
- JSON 序列化 → DAG 结构可视化、持久化、可比较
- PlantUML 免费获得

---

### Tier 2 — 结构化提升（中等投入）

#### ③ 用条件边统一 light/medium/full 三模式

当前需要两套完整图。用 `EXCLUSIVE` 网关 + `ConditionComponent` 合并为**一套图**：

```java
// 构建包含所有节点的完整 DAG
// 在模式分流处加 EXCLUSIVE 网关：
spec.addExclusive("modeGate").metaPut("phase", "dispatch");

class ModeRouter implements ConditionComponent {
    public String evaluate(FlowContext ctx) {
        String mode = ctx.getOrDefault(KEY.MODE, "full");
        return switch (mode) {
            case "light"  -> "pm";          // 跳过辩论+plan+trader+风险
            case "medium" -> "debate-0";    // 1轮辩论后进PM
            default       -> "debate-0";    // full: 完整链路
        };
    }
}
```

**收益**：
- 一套 DAG 定义、一套 `buildResult`、所有模式共享同一份节点注册和 interceptor
- 新增模式无需新建图结构
- 调试时只需一个 PlantUML 图
- 条件边也可以用于其他场景：quality_gate 得分过低时走不同路径、风险评分超阈值时走保守路线等

#### ④ FlowMarker 替代 taskRegistry

**当前**：
```java
// 手动注册（15行样板）
taskRegistry.put("marketAnalyst", this::marketAnalyst.analyze);
// ...

// 手动解析
private TaskComponent resolveTask(String name) {
    return taskRegistry.get(name.substring(1)); // strip @ prefix
}
```

**优化后**：
```java
// 每个 analyst 标注自己的能力
@FlowMarker("analyst:market")
class MarketAnalyst implements Analyst { ... }

// DAG 中引用 marker
spec.addActivity("marketAnalyst").task("!analyst:market");

// 引擎自动解析，无需 resolveTask()
engine.register(marketAnalyst);
```

**收益**：
- `taskRegistry` 和 `resolveTask()` 完全消失（~35 行删除）
- Marker 支持**多标签匹配** — 例如 PolicyAnalyst 标注 `@FlowMarker("analyst:policy")` + `@FlowMarker("market:cn")`，未来跨市场时可动态选择
- 分析师与 DAG 节点的绑定从编译期硬编码变成运行时匹配
- 新增分析师只需：实现接口 + 加注解 + 注册到引擎 + 在 DAG 中加节点

---

### Tier 3 — 架构演进（战略方向）

#### ⑤ Typed State（LangGraph 核心思想）

LangGraph 的核心设计：State 是 Schema，每个节点是 `State → State` 的函数。

**当前**：
```java
ctx.put(KEY.DECISION, "BUY");
ctx.getOrDefault(KEY.CONFIDENCE, "50");  // 类型丢失，返回 Object
```

**优化后**：
```java
public record DiagnosisState(
    // 输入
    String code, Market market, String mode,
    GlobalQuote quote, List<KLineBar> klines,
    // 分析师产出
    Map<String, AnalystReport> reports,
    // 中间产出
    String thesis, List<DebateRound> debateTranscript,
    InvestmentPlan plan, TradingStrategy strategy,
    RiskAssessment risk,
    // 最终产出
    DiagnosisResult result
) {
    public DiagnosisState withReports(Map<String, AnalystReport> r) {
        return new DiagnosisState(code, market, mode, quote, klines,
            r, thesis, debateTranscript, plan, strategy, risk, result);
    }
    // ... 每个字段的 withXxx() 方法
}
```

每个节点变成纯函数：
```java
DiagnosisState collect(DiagnosisState s) { ... }
DiagnosisState managerSynthesize(DiagnosisState s) { ... }
DiagnosisState pmDecide(DiagnosisState s) { ... }
```

**收益**：
- 类型安全：IDE 自动补全，重构安全
- 自文档化：DiagnosisState 的字段列表就是数据流图
- 可测试：每个节点是纯函数，输入构造一个 State，断言输出 State
- Node 的输入/输出契约一目了然
- 注意：这需要定义 `ImmutableDiagnosisState`（Java record）和 `MutableDiagnosisState`（builder 模式），因为引擎在多线程并行节点间需要隔离状态修改

#### ⑥ Checkpoint via Interceptor（替换 DiagnosisCheckpoint）

```java
public class CheckpointInterceptor implements FlowInterceptor {
    @Override
    public void onNodeEnd(FlowContext ctx, Node node) {
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);
        Path file = checkpointPath(code, market);
        Files.createDirectories(file.getParent());
        Files.writeString(file, ctx.toJson());  // 全量序列化
    }
}
```

**收益**：
- `DiagnosisCheckpoint.SAVED_KEYS` 白名单消失 → 自动全量保存
- `ctx.toJson()` 能处理复杂对象（依赖 Freeway JSON 序列化）
- Interceptor 可叠加：Checkpoint + Diagnosis 两个 interceptor 各司其职
- 未来可在 `onNodeStart` 中检测断点续跑

#### ⑦ 子图组合

```java
// 辩论子图（独立定义、独立测试）
GraphSpec2 debateGraph = DebateGraph.build(debateRounds);
// 风险辩论子图
GraphSpec2 riskGraph = RiskGraph.build(riskRounds);
// 分析师团队子图
GraphSpec2 analystGraph = AnalystGraph.build(AnalystRegistry.ALL);

// 主图引用子图
spec.addActivity("analyst-phase").task(analystGraph).linkAdd("quality_gate");
spec.addActivity("debate-phase").task(debateGraph).linkAdd("plan");
spec.addActivity("risk-phase").task(riskGraph).linkAdd("pm");
```

**收益**：
- 分析师团队、辩论链、风控链各自独立定义和测试
- 组合时只需连线
- 可复用：同一份 analyst 子图用于诊断、回测、批量分析
- 可替换：dev 环境用 mock 子图，prod 环境用真实 LLM 子图

#### ⑧ LOOP 节点替代硬编码轮次

**当前**：辩论 3 轮 = `bull-0 → bear-0 → bull-1 → bear-1 → bull-2 → bear-2`（6 个节点）

**优化后**（LOOP 节点 + 动态轮次）：
```java
spec.addLoop("debate-loop")
    .title("多空辩论")
    .metaPut("maxRounds", debateRounds)
    .task(debateSubgraph)
    .linkAdd("plan");
```

**收益**：
- 辩论轮次从 DAG 结构变成运行时参数
- 支持提前终止（`ConditionComponent` 检测到无新论据时 break）
- DAG 节点数从 23 降到 ~18

---

## 四、优先级与投入估算

| 优先级 | 改动 | 删除行 | 新增行 | 风险 | 测试负担 |
|---|---|---|---|---|---|
| **P0** | FlowInterceptor 替代手动事件发射 | ~150 行（分散在12+文件） | ~60 行（1个文件） | 低 | SSE 流回归测试 |
| **P0** | 迁移 v2 GraphSpec | ~50 行重写 | ~70 行 | 低（v1→v2 机械映射） | DAG 结构比对 |
| **P1** | 条件边统一三模式 | ~40 行（删除 buildLight + 分支） | ~50 行（ModeRouter） | 中（DAG 行为变化） | 全模式回归 |
| **P1** | FlowMarker 替代 taskRegistry | ~35 行（registry + resolveTask） | ~10 行（注解 + engine.register） | 低 | 所有诊断端点 |
| **P2** | Typed State | 大量重写 | ~200 行 | 高（全链路改动） | 需要新测试 |
| **P2** | Checkpoint Interceptor | ~60 行（DiagnosisCheckpoint） | ~30 行 | 低 | checkpoint 功能测试 |
| **P3** | 子图组合 | 结构重构 | ~100 行 | 中 | 单元测试收益 |
| **P3** | LOOP 节点 | 6 个节点 → 1 个 | ~20 行 | 低 | 辩论轮次测试 |

---

## 五、目标架构图

```
                          ┌─────────────────────────────────────┐
                          │        FlowInterceptor 层            │
                          │  ┌───────────────────────────────┐  │
                          │  │ DiagnosisInterceptor          │  │
                          │  │  onNodeStart() → SSE event    │  │
                          │  │  onNodeEnd()   → SSE event    │  │
                          │  └───────────────────────────────┘  │
                          │  ┌───────────────────────────────┐  │
                          │  │ CheckpointInterceptor         │  │
                          │  │  onNodeEnd() → ctx.toJson()   │  │
                          │  └───────────────────────────────┘  │
                          └─────────────────────────────────────┘
                                      ↕ (观察 FlowContext)
┌─────────────────────────────────────────────────────────────────────────┐
│                          DAG (v2 GraphSpec2)                            │
│                                                                         │
│  start → collect → fork ─┬─ marketAnalyst ─┐                           │
│                          ├─ fundamentals   ─┤                           │
│                          ├─ sentiment      ─┤                           │
│                          ├─ news           ─┼─→ join → quality_gate     │
│                          ├─ policy         ─┤          │                │
│                          ├─ lockup         ─┤     [when: score<B?]      │
│                          └─ hotMoney       ─┘       ↓                   │
│                                               [EXCLUSIVE: modeGate]     │
│                                              ╱      │        ╲          │
│                                         light    medium     full        │
│                                           │        │         │          │
│                                           │   debate-loop   │          │
│                                           │    (1 round)    │          │
│                                           │        │    debate-loop    │
│                                           │        │    (3 rounds)     │
│                                           │        │         │          │
│                                           └────────┼─────────┘          │
│                                                    │                    │
│                                               plan → trader             │
│                                                    │                    │
│                                              risk-loop (N rounds)       │
│                                                    │                    │
│                                                    pm → end             │
└─────────────────────────────────────────────────────────────────────────┘
                                      ↕
                          ┌───────────────────────┐
                          │   DiagnosisState       │
                          │   (typed record)       │
                          │   每个节点: S → S      │
                          └───────────────────────┘
```

---

## 六、总结

Freeway 1.3.1 带来的 **FlowInterceptor** 和 **v2 GraphSpec** 恰好解决了 agent 当前最突出的两个痛点：事件发射散落各处，以及 DAG 元数据与代码分离。这两个改动投入极小、风险很低，但代码质量提升显著——预计 **删除 ~200 行样板代码，新增 ~130 行集中逻辑**。

更长远来看，**Typed State + 条件路由** 是 LangGraph 给 DAG-based agent 架构的最大启示：节点应当被建模为类型化的状态转换函数，而路由应当是运行时的、基于状态的决策，而非编译期的、硬编码的分支。
