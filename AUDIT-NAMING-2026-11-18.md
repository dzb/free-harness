# Free-harness 包/类命名审计与改造方案

> 审计日期：2026-11-18  
> 审计对象：`main @ 2b189cdc`（代码工作区 clean；本报告为新增未跟踪文档）  
> 审计范围：Maven 模块名、Java package、class/interface/record 名、路由 handler 名、持久化/API/文档中的命名漂移  
> 结论：**命名整体可读，但历史迁移留下了“多套词汇 + 未完成改名 + 包与职责错位”。当前命名成熟度约 4/10；不是不能看，而是继续加功能会持续制造同名不同义。**

本轮不重新审计金融正确性、安全、回测口径；上一份 [AUDIT-2026-11-18.md](AUDIT-2026-11-18.md) 已覆盖。本轮只回答一个问题：**包和类应该怎样命名、按什么顺序改、哪些名字绝对不能动。**

---

## 目录

1. [执行摘要](#1-执行摘要)
2. [审计方法与命名判据](#2-审计方法与命名判据)
3. [总体命名画像](#3-总体命名画像)
4. [高优先级命名问题](#4-高优先级命名问题)
5. [目标命名规范](#5-目标命名规范)
6. [目标包结构](#6-目标包结构)
7. [分阶段改造路线](#7-分阶段改造路线)
8. [Rename 映射表](#8-rename-映射表)
9. [不能改的名字与兼容边界](#9-不能改的名字与兼容边界)
10. [验收与 CI 门禁](#10-验收与-ci-门禁)
11. [值得保留的好命名](#11-值得保留的好命名)
12. [附录：盘点与证据](#附录盘点与证据)

---

## 1. 执行摘要

### 1.1 一句话结论

**这个项目的命名问题不是“名字不好听”，而是“同一个概念有太多名字、同一个名字承载了太多概念”。**  
最危险的三处不是 `KLine/Kline` 拼写，而是：

1. **两个 `Freshness` 枚举**：同名不同义，选错会静默改变数据新鲜度语义。
2. **`appDir` 参数 vs `dataRoot` 绑定**：绑定已经改名，14 处参数仍叫 `appDir`，容易把用户级目录当 app 级目录用。
3. **`AnalysisModule` 实际是诊断模块**：`app/analysis` 同时放诊断、回测、组合、运维四个域，新代码很容易接错模块。

### 1.2 命名评分

| 维度 | 评分 | 判断 |
|---|---:|---|
| 模块/POM 命名 | 4/10 | artifact 名尚可，display name 与职责不一致 |
| 包的内聚性 | 4/10 | `market` 根包、`market.store`、`app.analysis` 都是拼盘 |
| 类名角色后缀 | 5/10 | `Service/Store/Client/Adapter` 大体可用，但 `Manager/Default/V2` 混杂 |
| 领域词汇一致性 | 3/10 | Analysis/Analyse/Analyst/Diagnosis；KLine/Kline；Data/Fundamentals/FinData |
| API/前端命名 | 4/10 | `Cn*` 冗余、`ChatView` 重名、`/agent` 页面标题写成“设置” |
| 文档与代码同步 | 4/10 | AGENTS/POM/`docs/strategy-plugin.md` 仍引用已不存在的名字 |
| **综合** | **4/10** | **可维护性风险高于“审美问题”** |

### 1.3 最值得先做的六件事

1. 把三个 POM 的 `<name>` 改成与 artifact 一致：`Data` → `Market Data`，`Analyst` → `Diagnosis`，`Stock Picking` → `Strategy`。
2. 把 `AnalysisModule` 改名为 `DiagnosisModule`，并把 `app/analysis` 拆成 `app.diagnosis/backtest/portfolio/ops`。
3. 统一 `Freshness`：删掉根包与 `DataSpec` 内两份枚举，只保留一份；`DiagnosisFreshness` 改名 `DiagnosisFingerprint`。
4. 把 14 处 `Path appDir` 参数改为 `Path dataRoot`；`DataPackService` 不要再忽略注入路径。
5. 统一 `KLine` 拼写，并把 `KlineStore`/`KlineIngestService`/`KlineMarketDataAccess`/`PeriodKlineDeriver` 纳入同一次机械改名。
6. 删除空包 `agent/memory`、`market/tools`，清理 AGENTS 的 `AnalystMarket`、`tools/MigrateH2ToSqlite`、`BacktestPlans` 等过期名字。

---

## 2. 审计方法与命名判据

### 2.1 实际盘点

- 6 个 Maven 模块、**364 个主 Java 文件**、约 **6.1 万行**主代码。
- 按 package 统计文件数/行数，识别“根包拼盘”和“包名与内容不符”。
- 全文扫描类名后缀、缩写、同义词、复数形式、空包、POM display name。
- 对照 AGENTS / README / docs 与代码中的类名。
- 对若干关键类阅读职责，避免“只看名字就下结论”。

### 2.2 本次采用的命名判据

1. **一个概念一个词**（ubiquitous language）。  
   同一概念在代码、文档、API、持久化中使用同一个词；同义词只保留在历史兼容层。
2. **一个词一个概念**。  
   不允许 `Analysis` 同时表示“agent 的分析能力”“诊断流水线”“app 的 wiring 包”。
3. **后缀表达角色，不表达模糊的“服务感”**。  
   `Service/Store/Client/Adapter/Handler/Ability/Module/Plugin/Policy/Engine/Runner` 各有明确职责。
4. **包表达边界，不表达前缀**。  
   `Data*`、`Analysis*` 这种按前缀堆类的包，通常说明边界没有想清楚。
5. **类名不携带实现/版本**。  
   `Default`、`V2`、`Impl` 只在确实需要区分实现时使用，且应有更具体的名字。
6. **缩写有统一规则**。  
   `Llm/Pm/Mcp/Cn/Api/Http/Json` 这类按“首字母大写 + 其余小写”处理；`KLine` 是领域符号，单独成规；品牌名保留厂商大小写。
7. **公共契约与内部实现分开命名**。  
   `/api/analysis`、SSE `analysis:start` 可以保留“analysis”作为对外词汇；内部领域统一叫 `diagnosis`。

---

## 3. 总体命名画像

### 3.1 包体量：三个明显的“拼盘”

| 包 | 文件数 | 行数 | 问题 |
|---|---:|---:|---|
| `com.jujin.harness.market`（根包） | 25 | 2900 | 值类型 + 事件 + HTTP 客户端 + 路径/IO 工具混在一起 |
| `com.jujin.harness.market.store` | 16 | 3924 | 存储 + 会话 + 就绪检查 + DB 连接 + 写闸门 |
| `com.jujin.harness.market.service` | 16 | 3397 | 服务 + Ability + 权限规则存储 |
| `com.jujin.harness.app.analysis` | 12 | 2475 | 诊断/回测/组合/运维四域 wiring |
| `com.jujin.harness.app.analysis.handler` | 17 | 2109 | 17 个 handler 文件覆盖所有域 |
| `com.jujin.harness.diagnosis`（根包） | 16 | 3839 | 引擎门面 + LLM + 结果 + 复盘 + 缓存 |
| `com.jujin.harness.diagnosis.persona` | 14 | 1775 | 7 分析师 + 2 非分析师节点 + 工具类 |

这些包不是“文件多”，而是**包里同时住了多个职责**。命名审计的第一结论是：**先拆包，再改名**；否则把 `DataService` 改成 `MarketDataFacade` 只是换了个更长的名字。

### 3.2 后缀统计（顶层文件）

```text
Service   29
Store     15
Handlers  23
Client    16
Adapter   19
Ability   13
Module     8
Engine     5
Plugin     5
Guard      4
Policy     6
Utils      4
Manager    4
```

`Service` 与 `Handlers` 的数量说明了两件事：

- “Service” 已经成为默认后缀，包含注入服务、静态工具、长任务、门面，角色不清晰。
- “Handlers” 既表示“一组路由”，又出现在 `Handlers` 这个通用工具类上，后缀承载了两种粒度。

### 3.3 同词多义（最危险）

| 词 | 当前承载的含义 | 冲突点 |
|---|---|---|
| `Analysis` | `app/analysis` 包、`AnalysisModule`（诊断 wiring）、`AnalysisAbility`（agent 的分析能力）、`/api/analysis`（对外诊断 API）、`AnalyseGraph`（DAG） | 一个词横跨四个层 |
| `Data` | `DataService`、`DataFeed`、`DataRouter`、`LocalDataStore`、`DataSession`、`DataSpec`、`DataItem`、`DataTopic`、`DataLayout`、`DataModule` | 无法从名字判断是“源”“缓存”“路由”“会话”还是“规格” |
| `Freshness` | 根包 `Freshness` 枚举、`DataSpec.Freshness` 内嵌枚举、`DiagnosisFreshness` 类、`FreshnessAlert` | 前三者语义不同，名字相同 |
| `Memory` | `MemoryStore`（长期沉淀）、`DiagnosisMemory`（per-ticker 复盘）、`ChatSessionStore`（对话原文）、`DataSession`（数据抓取会话） | AGENTS 已划界，但包/类名仍未体现 |
| `Session` | `ChatSessionStore`、`ConversationSession`、`DataSession` | 用户会话、画像引导会话、数据抓取会话三种 |
| `Portfolio` | `PortfolioManager`（回测账本）、`PortfolioService`（账户执行）、`PortfolioAbility`（agent 工具）、`PortfolioModule`（wiring） | 四层同名 |
| `Store` | SQLite 表门面、JSONL 缓存、权限规则源、长任务服务 | `PermissionRuleStore` 在 `service` 包；`LocalDataStore` 不是 Store |

### 3.4 同义多词

| 概念 | 当前使用的词 | 建议 |
|---|---|---|
| 诊断流水线 | `Diagnosis` / `Analysis` / `Analyse` / `Analyst` / `Research` | 内部统一 `Diagnosis`；`Analysis` 只保留为对外 API 词汇 |
| K 线 | `KLine` / `Kline` | 统一 `KLine`（见 §7） |
| 基本面 | `Fundamentals` / `FinData` / `Financials` / `Fundamental` | 统一 `Fundamentals` |
| 标的 | `Stock` / `Ticker` / `Code` | `Stock` 为领域实体；`ticker` 仅表示原始输入字符串 |
| 持仓 | `Position` / `Lot` / `Holding` | 回测持仓、税务批次、账户快照三者分开命名 |
| 成交 | `Order` / `Trade` / `TradeRow` | `Order` 意图、`Trade` 已成交、`TradeRow` 持久化行 |
| 策略 | `StrategyDef` / `TradingStrategy` / `StrategyDescriptor` / `StrategyPlugin` / `BacktestPlan` | 评分画像、交易策略、插件、回测装配分开 |
| 运行 | `Run` / `Job` / `Task` | `Run` 执行、`Job` 异步句柄、`Task` 调度任务 |
| 模块 | `Module` / `App` / `Application` | 只让 IoC wiring 用 `*Module`；应用入口用 `Application` |

---

## 4. 高优先级命名问题

### N1 [P1] 模块 display name 与 artifact/职责不一致

**证据**

- [free-harness-diagnosis/pom.xml](free-harness-diagnosis/pom.xml#L13-L15)：artifact 是 `free-harness-diagnosis`，display name 是 **`Freeway :: Harness :: Analyst`**。
- [free-harness-market/pom.xml](free-harness-market/pom.xml#L13-L15)：artifact 是 `free-harness-market`，display name 是 **`Freeway :: Harness :: Data`**；description 还写“四合一: model/client/store/data”。
- [free-harness-strategy/pom.xml](free-harness-strategy/pom.xml#L13-L15)：artifact 是 `free-harness-strategy`，display name 是 **`Freeway :: Harness :: Stock Picking`**；description 只列 momentum/value/garp，漏了 aigu。
- [free-harness-app/pom.xml](free-harness-app/pom.xml#L14)：display name 是 `App (Umbrella)`，比 artifact 更口语化。

**影响**

- Maven 报告、发布说明、IDE 模块树、日志/诊断输出都会显示旧名字。
- `Analyst` 让人以为模块只包含分析师，实际包含整个诊断引擎；`Data` 让人以为只含数据客户端，实际还包含 web/mcp/memory/ability。
- description 是发布包元数据的一部分，当前已经过时。

**建议**

| artifact | 当前 name | 目标 name |
|---|---|---|
| `free-harness-agent` | `Agent` | `Agent Framework` |
| `free-harness-market` | `Data` | `Market Data` |
| `free-harness-strategy` | `Stock Picking` | `Strategy` |
| `free-harness-diagnosis` | `Analyst` | `Diagnosis` |
| `free-harness-backtest` | `Backtesting` | `Backtest` |
| `free-harness-app` | `App (Umbrella)` | `Application` |

这是零运行时风险的改动，应放在第一个 PR。

---

### N2 [P1] `app/analysis` 是四域拼盘，`AnalysisModule` 实际是诊断模块

**证据**

- [AnalysisModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/AnalysisModule.java#L44)：类名 `AnalysisModule`，实际绑定 `AnalyseGraph`、`PmLoopDiagnosis`、`LlmClient`、`DiagnosisRunService`、`DiagnosisStoreV2`，并接线 `/api/analysis/*`。
- [BacktestModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/BacktestModule.java#L34)、[PortfolioModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/PortfolioModule.java#L19)、[OpsModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/OpsModule.java#L27) 全部住在 `app/analysis`。
- `app/analysis/handler` 同时有 `CnDiagnosisHandlers`、`BacktestHandlers`、`BatchHandlers`、`PortfolioHandlers`、`AccountHandlers`、`MemoryHandlers`、`SearchHandlers`、`SystemHandlers`、`OpsHandlers`、`ToolHandlers`、`ReplayHandlers`。
- AGENTS 也把 `AnalysisModule` 描述为“诊断编排/LLM”，见 [AGENTS.md](AGENTS.md#L188-L195)。

**影响**

- 新开发者看到 `AnalysisModule` 会以为它是通用分析模块，实际只做诊断 wiring。
- `analysis` 包名与 `free-harness-diagnosis` 的领域名冲突；`analysis` 同时是 API 前缀、app 包名、agent 能力名。
- 四个 Module 的依赖关系无法从包名看出；`BacktestModule` 还承担评分/标定，`OpsModule` 承担 memory/search/admin。

**建议**

```text
com.jujin.harness.app.diagnosis   DiagnosisModule, DiagnosisRunService, DiagnosisInFlight, api/
com.jujin.harness.app.backtest    BacktestModule, BacktestRunService, CalibrationService, api/
com.jujin.harness.app.portfolio   PortfolioModule, AccountService, PortfolioService, api/
com.jujin.harness.app.ops         OpsModule, DataPackService, MemoryApi, SearchApi, AdminApi
```

`AnalysisModule` → `DiagnosisModule` 是首选改名的第一项，因为它是最容易被误读的“假名”。

---

### N3 [P1] `Analysis / Analyse / Analyst / Diagnosis` 四词混用

**证据**

- 类名同时存在：[AnalyseGraph.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/AnalyseGraph.java)、[AnalysisModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/AnalysisModule.java#L44)、[AnalysisAbility.java](free-harness-agent/src/main/java/com/jujin/harness/agent/ability/AnalysisAbility.java#L14)、[AnalystRegistry.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/AnalystRegistry.java#L21)、以及 16 个 `Diagnosis*` 类。
- `AnalysisAbility` 的 Javadoc 仍写 id 为 `analyst-fundamentals`（连字符），实际 `AnalystAnalysisAdapter.id()` 返回 `analyst.role()` = `analyst_fundamentals`（下划线），见 [AnalystAnalysisAdapter.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/persona/AnalystAnalysisAdapter.java#L29-L30) 与 [AnalysisAbility.java](free-harness-agent/src/main/java/com/jujin/harness/agent/ability/AnalysisAbility.java#L16-L17)。
- [AnalysisModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/AnalysisModule.java#L98-L118) 仍以 `analyst-market`、`analyst-fundamentals` 等连字符 key 注册分析能力；而 `RoleCatalog` 规定唯一 id 是 `analyst_technical`、`analyst_fundamentals`（下划线）。
- `AgentEvent` 的 SSE 类型使用 `analysis:start` / `analysis:done`，而事件类叫 `DiagnosisStarted` / `DiagnosisDone`（[AgentEvent.java](free-harness-market/src/main/java/com/jujin/harness/market/AgentEvent.java#L47-L63)）。

**影响**

- “Analysis”在四个层各有含义，阅读代码时必须靠包名猜。
- 注册 key 与 ability id 不一致，虽然 `AnalysisAbilityRegistry` 目前按 `id()` 建索引（所以功能没炸），但任何按 extension key 的工具/日志/测试都会看到两套 id。
- 对外 API 用 `analysis`、内部领域用 `diagnosis` 本身不是错，但需要**显式的边界翻译**，不能到处混用。

**建议**

- **内部领域统一 `Diagnosis`**：`DiagnosisGraph`（替代 `AnalyseGraph`）、`DiagnosisModule`、`DiagnosisService`/`DiagnosisExecutor`。
- **`AnalysisAbility` 保留**，但只表示 agent 的“可追问分析能力”；不要让 `AnalysisModule` 也用它。
- **对外 API 保留 `/api/analysis` 和 SSE `analysis:*`**，作为兼容词汇；文档写一句“public API term = analysis, internal domain = diagnosis”。
- 注册 key 统一用 `analyst_technical` 等 snake id；若 `AnalysisAbilityRegistry` 只按 id 索引，删除无意义的连字符 key，或统一改为 snake。

---

### N4 [P1] 两个 `Freshness` 枚举 + 一个 `DiagnosisFreshness` 类，同名不同义

**证据**

- 根包 [Freshness.java](free-harness-market/src/main/java/com/jujin/harness/market/Freshness.java#L17-L24)：`REALTIME, TODAY, LAST_TRADING_DAY, RECENT, WEEK, ANY`，表示“容忍多少天”。
- [DataSpec.java](free-harness-market/src/main/java/com/jujin/harness/market/spi/DataSpec.java#L23-L36) 内嵌 `Freshness`：`REALTIME, INTRADAY, DAILY, NEWS_CYCLE, FUNDAMENTAL, STABLE`，表示“数据类别的新鲜度语义”。
- [DiagnosisFreshness.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisFreshness.java#L41) 不是新鲜度，而是**诊断缓存指纹计算器**（logicHash + dataFingerprint）。
- `Freshness` 还出现在 `DataOpsHandlers.DataFreshness` 与 `AgentEvent.FreshnessAlert` 中。

**影响**

- 同一个简单名 `Freshness` 有三种语义；`new Freshness`/`import` 选错时编译器不一定报错（因为类型不同但名字相近，容易 import 错）。
- `DataService` 用根枚举，`LocalDataStore` 用 `DataSpec.Freshness`，两条数据读取路径对“新鲜”的定义不同；这与之前的两个新鲜度口径问题叠加。
- `DiagnosisFreshness` 让人以为是“新鲜度值”，实际是缓存键。

**建议**

- 定义唯一 `com.jujin.harness.market.model.Freshness`，合并两套值，并提供 `maxAge`/`Duration`；删除内嵌 `DataSpec.Freshness`。
- `DiagnosisFreshness` → `DiagnosisFingerprint`（或 `DiagnosisCacheKey`）。
- `FreshnessAlert` 保留，表示“数据新鲜度告警”；`DataFreshness` handler 可改 `DataFreshnessApi`。

---

### N5 [P1] `dataRoot` 绑定已改名，14 处参数仍叫 `appDir`

**证据**

- [DataModule.java](free-harness-market/src/main/java/com/jujin/harness/market/DataModule.java#L100-L109)：注释明确“绑定 id 由 appDir 改名 dataRoot”，并 `b.bind(Path.class).id("dataRoot")`。
- 但以下类的构造参数仍叫 `Path appDir`：
  - [UserProfileStore.java](free-harness-app/src/main/java/com/jujin/harness/profile/UserProfileStore.java#L25)
  - [DataPackService.java](free-harness-app/src/main/java/com/jujin/harness/analysis/DataPackService.java#L31-L34)
  - [BacktestAbility.java](free-harness-app/src/main/java/com/jujin/harness/analysis/BacktestAbility.java#L39)
  - [BatchDiagnosisService.java](free-harness-app/src/main/java/com/jujin/harness/analysis/BatchDiagnosisService.java#L53)
  - [WeightCalibrationService.java](free-harness-app/src/main/java/com/jujin/harness/analysis/WeightCalibrationService.java#L89)
  - [BacktestSerializer.java](free-harness-backtest/src/main/java/com/jujin/harness/backtest/BacktestSerializer.java#L22)
  - [DataBackfillService.java](free-harness-market/src/main/java/com/jujin/harness/market/collector/DataBackfillService.java#L103)
  - [AccountStore.java](free-harness-market/src/main/java/com/jujin/harness/market/store/AccountStore.java#L78)
  - [RecommendationService.java](free-harness-strategy/src/main/java/com/jujin/harness/strategy/RecommendationService.java#L38)
- `DataPackService` 的 `appDir` 参数**完全未使用**，实际用 `DataLayout` 静态路径（[DataPackService.java](free-harness-app/src/main/java/com/jujin/harness/analysis/DataPackService.java#L31-L34)）。
- `SectorRSService` 的 `baseDir` 字段只赋值、未见使用（[SectorRSService.java](free-harness-market/src/main/java/com/jujin/harness/market/service/SectorRSService.java#L38-L66)）。

**影响**

- `appDir` 在旧语义里是“app 级共享目录”，新绑定是“用户级 dataRoot”；参数名会诱导新代码把用户数据写入 app 级路径，或反之。
- 未使用参数/字段是“改名做了一半”的强信号，后续很容易被复制。

**建议**

- 全量把 `Path appDir` 参数改为 `Path dataRoot`；`DataPackService` 要么使用注入值，要么删除参数，避免“注入了但不用”。
- 删除 `SectorRSService.baseDir` 字段或真正使用它。
- 在 AGENTS/代码注释里只保留 `dataRoot`（用户级）/`appDataDir`（app 级）两个词，不再用 `appDir`。

---

### N6 [P2] `Data*` 四层访问对象：名字不表达层次

**证据**

| 类 | 实际职责 | 名字问题 |
|---|---|---|
| [DataService.java](free-harness-market/src/main/java/com/jujin/harness/market/service/DataService.java#L34) | 消费端 read-through 门面 | 太泛，无法和 `DataFeed`/`DataRouter` 区分 |
| [DataFeed.java](free-harness-market/src/main/java/com/jujin/harness/market/DataFeed.java#L25) | SourceAdapter 并行采集 + failover | `Feed` 像数据流，实际是“源聚合器” |
| [DataRouter.java](free-harness-market/src/main/java/com/jujin/harness/market/service/DataRouter.java#L36) | 本地/采集路由决策表 | `Router` 像 HTTP 路由，实际是“可用性策略” |
| [LocalDataStore.java](free-harness-market/src/main/java/com/jujin/harness/market/store/LocalDataStore.java#L39) | cache-or-fetch 数据读取 | 叫 Store，实际是 reader/facade |
| [DataSession.java](free-harness-market/src/main/java/com/jujin/harness/market/store/DataSession.java#L37) | 一次诊断的已解析 topic 缓存 | 叫 Session，实际是 fetch snapshot |
| [DataSpec.java](free-harness-market/src/main/java/com/jujin/harness/market/spi/DataSpec.java#L15) | 数据请求规格（topic/freshness/minItems/allowFetch） | 放在 SPI 包，实际是 model/request |
| [DataReadinessChecker.java](free-harness-market/src/main/java/com/jujin/harness/market/store/DataReadinessChecker.java#L26) | 只读就绪报告 | 放在 store 包，实际是 service/diagnostic |

**影响**

- 新人必须读每个类的 Javadoc 才知道“谁调谁”；`DataService` 依赖 `DataFeed`、`DataRouter`、`LocalDataStore`，四者关系无法从名字看出。
- `DataSpec` 在 `spi` 包但并非 SPI；容易被误认为扩展点。

**建议**

```text
market.model.DataRequest        (old DataSpec)
market.model.DataTopic/DataCategory/DataItem
market.source.DataFeed         (old DataFeed; 保持名字也可)
market.service.DataAvailabilityRouter (old DataRouter)
market.service.MarketDataFacade       (old DataService)
market.store.CachedDataReader         (old LocalDataStore)
market.store.DataFetchSnapshot        (old DataSession)
market.service.DataReadinessService   (old DataReadinessChecker)
```

`DataFeed` 可以保留，但 Javadoc 要明确它是“源集合 + failover”，不是消费端 facade。

---

### N7 [P2] `KLine` / `Kline` 两套拼写

**证据**

- `KLine` 家族：`KLineBar`、`KLineCacheManager`、`BaiduKLineClient`、`BaiduKLineAdapter`、`SinaKLineClient`、`TencentKLineClient`、`HiThinkKLineAdapter`、`DbKLineAdapter`、`IndexKLineCollector`。
- `Kline` 家族：`KlineStore`、`IndexKlineStore`、`KlineIngestService`、`KlineMarketDataAccess`、`PeriodKlineDeriver`。
- 方法名同样分裂：`getKLine`/`loadKline`、`formatKlineBars`/`backfillKLineDaily`。
- 统计：9 个 `*KLine*.java`，5 个 `*Kline*.java`；`KLine` 标识符 23 个，`Kline` 15 个（本次扫描）。

**影响**

- 搜索/重构时容易漏一半；同一模块里 `IndexKLineCollector` 与 `IndexKlineStore` 并列，读者会怀疑是两个不同概念。
- 对外 API `/api/quote/{code}/kline` 用小写，类名两套，更增加了不一致。

**建议**

- 选择 **`KLine`** 作为唯一拼写（“K 线”是领域符号，且现有类更多）。
- 机械改名：`KlineStore` → `KLineStore`、`IndexKlineStore` → `IndexKLineStore`、`KlineIngestService` → `KLineIngestService`、`KlineMarketDataAccess` → `KLineMarketDataAccess`、`PeriodKlineDeriver` → `PeriodKLineDeriver`；方法名同步。
- 保留 API 路径 `/kline` 不变（URL 小写是惯例），只统一 Java 标识符。

---

### N8 [P2] Portfolio/Account/Position/Lot/Holding/Trade/Order 术语重叠

**证据**

- 四个 `Portfolio*` 类：
  - [PortfolioManager.java](free-harness-backtest/src/main/java/com/jujin/harness/backtest/PortfolioManager.java)（回测账本）
  - [PortfolioService.java](free-harness-app/src/main/java/com/jujin/harness/analysis/PortfolioService.java#L56)（账户侧执行）
  - [PortfolioAbility.java](free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java)（agent 工具）
  - [PortfolioModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/PortfolioModule.java#L19)（wiring）
- 持仓/成交词：
  - `backtest.Position`（回测持仓）
  - `AccountStore.Lot`（FIFO 批次）
  - `PortfolioService.Holding`（账户快照）
  - `PortfolioService.Trade`（已成交）
  - `AccountStore.TradeRow`（持久化行）
  - `backtest.trade.Order`（意图）
- `AccountStore.Account`（账户记录）与 `PortfolioService.PortfolioState`（组合状态）边界不清。

**影响**

- 讨论“持仓”时无法确定是 `Position`、`Lot` 还是 `Holding`；讨论“成交”时无法确定是 `Order`、`Trade` 还是 `TradeRow`。
- 这是上一轮 P0-3 金融正确性问题的命名土壤：两套组合实现用了不同的词，规则也容易分叉。

**建议**

- 先定 glossary，再改类名：
  - `Position` = 回测/运行中的持仓状态；
  - `Lot` = 税务/成本批次（FIFO）；
  - `PositionSummary` 或 `HoldingView` = 账户查询快照（替代 `Holding`）；
  - `Order` = 交易意图；
  - `Trade` = 已成交记录；
  - `TradeRow` = 持久化行（或 `TradeRecord`）。
- `PortfolioManager` → `BacktestPortfolio`；`PortfolioService` → `AccountTradingService`（或 `AccountPortfolioService`）；`PortfolioAbility` 保持（agent 工具名）但 Javadoc 说明它操作账户。
- `PortfolioModule` 保持（wiring），因为它确实是一个 module。

---

### N9 [P2] 五个“策略”抽象：StrategyDef / StrategyPlugin / StrategyDescriptor / TradingStrategy / BacktestPlan

**证据**

- [StrategyDef.java](free-harness-strategy/src/main/java/com/jujin/harness/strategy/StrategyDef.java#L14)：枚举，实际是“评分画像 + 因子权重”。
- [StrategyPlugin.java](free-harness-backtest/src/main/java/com/jujin/harness/backtest/StrategyPlugin.java#L9)：扩展点，负责创建 `BacktestPlan`。
- [StrategyDescriptor.java](free-harness-strategy/src/main/java/com/jujin/harness/strategy/runtime/StrategyDescriptor.java#L15)：继承 `StrategyPlugin`，再暴露 `TradingStrategy`、仓位、风控参数。
- [TradingStrategy.java](free-harness-strategy/src/main/java/com/jujin/harness/strategy/runtime/TradingStrategy.java#L22)：每日 `evaluate` 的交易行为。
- [BacktestPlan.java](free-harness-backtest/src/main/java/com/jujin/harness/backtest/BacktestPlan.java#L4)：`SignalProvider + PortfolioManager` 的二元组，不是“计划”。
- AGENTS 还引用 `BacktestPlans`（复数）与 `docs/strategy-plugin.md` 的 `BacktestPlans.scored(...)`，但代码里只有 `BacktestPlan`（[AGENTS.md](AGENTS.md#L59)、[docs/strategy-plugin.md](docs/strategy-plugin.md#L78-L105)）。

**影响**

- “Strategy”同时表示评分画像、交易行为、插件、回测装配；讨论“新增一个策略”时要先问“哪一层”。
- `BacktestPlan` 这个名字会被误读为配置/计划，实际只是运行时组件对。

**建议**

- `StrategyDef` → `ScoringProfile`（或 `ScoringStrategy`）。
- `TradingStrategy` 保留（名字准确）。
- `StrategyPlugin` 保留（扩展点）。
- `StrategyDescriptor` → `StrategyProvider`（或合并进 `StrategyPlugin`；当前是两层接口，先别急着合并）。
- `BacktestPlan` → `BacktestAssembly`/`BacktestComponents`；同时删除所有 `BacktestPlans` 文档引用。

---

### N10 [P2] 通用后缀与包位置不匹配

**证据**

- [Handlers.java](free-harness-app/src/main/java/com/jujin/harness/analysis/handler/Handlers.java#L26)：通用工具类，却叫 `Handlers`，与 23 个 `*Handlers` 路由组同名后缀。
- [Serialization.java](free-harness-app/src/main/java/com/jujin/harness/analysis/handler/Serialization.java#L13)：通用序列化辅助类，内嵌 `Serialize`（动词作类名），调用形态 `Serialization.Serialize.decode(...)`。
- [KEY.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/dag/KEY.java#L20)：常量类全大写，放在 `dag` 包；实际是 FlowContext 键契约，不是 DAG 节点。
- [Tools.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/persona/Tools.java#L9)：persona 包内包级工具类，名字过于通用。
- [GateService.java](free-harness-strategy/src/main/java/com/jujin/harness/strategy/GateService.java#L12)：全是静态方法，却用 `Service` 后缀。
- [MetricsHandler.java](free-harness-app/src/main/java/com/jujin/harness/app/MetricsHandler.java#L10)：路由 handler 放在 `app` 根包，不在 `handler` 包；同类 `ProfileHandlers` 在 `profile` 根包，`ChatHandlers` 在 `chat/handler`。
- `*Handlers` 23 个、`*Service` 29 个，后缀已经失去区分度。
- [WeightCalibrationService.java](free-harness-app/src/main/java/com/jujin/harness/analysis/WeightCalibrationService.java#L42)：名字是“权重标定”，实际做的是任意系统属性旋钮的网格搜索；`docs/strategy-design.md` 还说权重校准路径已移除（[strategy-design.md](docs/strategy-design.md#L148)），命名与文档互相打脸。
- [BacktestJobService.java](free-harness-app/src/main/java/com/jujin/harness/analysis/BacktestJobService.java#L28) 与 [BacktestRunStore.java](free-harness-market/src/main/java/com/jujin/harness/market/store/BacktestRunStore.java#L20)：HTTP 叫 `/jobs`、服务叫 `JobService`、库表叫 `backtest_runs`、存储类叫 `RunStore`，同一个执行对象有 job/run 两套词。

**影响**

- `Handlers.requireLlm` 与 `QuoteHandlers` 一个是工具、一个是路由组，名字无法区分。
- `Serialization.Serialize` 是典型的“名词包动词”嵌套，阅读和搜索都别扭。
- `KEY` 太通用，import 后无法知道是哪个域的键。

**建议**

- `Handlers` → `HttpHandlerSupport`/`HandlerSupport`。
- `Serialization` → `ResponseMapper`；`Serialization.Serialize.eventMap` → `ResponseMapper.eventMap`；删除内嵌 `Serialize`。
- `KEY` → `DiagnosisKeys`（保留所有字符串值不变）。
- `Tools` → `AnalystSearchTools`/`PersonaSearch`。
- `GateService` → `GateRules`（静态纯函数）。
- `MetricsHandler` 移到 `app.api` 或 `app.handler`；`ProfileHandlers` 移到 `profile.api`；统一 handler 包位置。

---

### N11 [P2] `Agent*` 前缀过度使用

**证据**

- [AgentEvent.java](free-harness-market/src/main/java/com/jujin/harness/market/AgentEvent.java#L7-L8)：实际是“前端 SSE 通知事件”，包含数据采集/诊断/预警，不全是 agent。
- [AgentHttpClient.java](free-harness-market/src/main/java/com/jujin/harness/market/http/AgentHttpClient.java#L31)：通用 HTTP 门面，所有数据源客户端都用。
- [AgentConfigLoader.java](free-harness-app/src/main/java/com/jujin/harness/app/AgentConfigLoader.java#L49)：应用配置加载器，不是 agent 配置。
- [AgentDatabases.java](free-harness-market/src/main/java/com/jujin/harness/market/store/AgentDatabases.java#L19)：experiments/diagnosis index 的数据库连接注册表，不是 agent 数据库。
- `AgentHeartbeat`、`AgentRunner`、`AgentSpec`、`AgentLoops` 这些才是 agent 领域。

**影响**

- `Agent` 被当作“本项目”的代称，导致真正的 agent 概念（AgentSpec/AgentRunner）被稀释。
- `AgentConfigLoader` 与 `AppModule`/`ConfigBootstrap` 的关系难以从名字看出。

**建议**

- `AgentEvent` → `NotificationEvent`/`SseEvent`（或 `AppEvent`），移到 `app/event` 或 `market/event`。
- `AgentHttpClient` → `HttpClientFacade`/`HttpTransport`，留在 `market/http`。
- `AgentConfigLoader` → `AppConfigLoader`。
- `AgentDatabases` → `AppDatabases`/`DatabaseRegistry`。
- 保留 `AgentSpec`/`AgentRunner`/`AgentHeartbeat` 等真正 agent 领域的名字。

---

### N12 [P2] `Diagnosis*` 前缀过载与 `V2`/`Default`

**证据**

- 全仓 16 个 `Diagnosis*` 顶层类（`diagnosis` 域 13 个 + `app` 编排 3 个）：`DiagnosisResult`、`DiagnosisEvent`、`DiagnosisFreshness`、`DiagnosisBrief`、`DiagnosisCloser`、`DiagnosisInFlight`、`DiagnosisInterceptor`、`DiagnosisMemory`、`DiagnosisPrompts`、`DiagnosisReplayService`、`DiagnosisRunService`、`DiagnosisSearchIndex`、`DiagnosisStoreV2`、`DiagnosisHistoryAbility`、`DiagnosisAttachmentStash`、`DiagnosisHandlers`。
- [DiagnosisStoreV2.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/DiagnosisStoreV2.java#L45)：`V2` 是版本号，不是职责；Javadoc 还引用已不存在的 `DiagnosisStore`（V1）。
- [LlmClientDefault.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/LlmClientDefault.java#L33)：`Default` 没有说明实际是 OpenAI-compatible HTTP 客户端。
- `DiagnosisHistoryAbility` 在 `store` 包，但它是 Ability，不是 store。
- `DiagnosisBrief` 是 formatter，不是 brief；`DiagnosisFreshness` 是 fingerprint，不是 freshness；`DiagnosisCloser` 是 closing service，不是 closer 对象。

**影响**

- 16 个同前缀类迫使读者靠后缀猜职责；`V2`/`Default` 让“实现选择”泄漏到领域名。
- `store` 包混入 Ability/formatter，包边界失真。

**建议**

- `DiagnosisStoreV2` → `JsonlDiagnosisStore`（去掉 V2；实现细节进名字）。
- `LlmClientDefault` → `HttpLlmClient`（或 `OpenAiCompatibleLlmClient`）。
- `DiagnosisFreshness` → `DiagnosisFingerprint`。
- `DiagnosisBrief` → `DiagnosisSummaryFormatter`。
- `DiagnosisCloser` → `DiagnosisClosureService`（如果确实有生命周期动作）。
- `DiagnosisHistoryAbility` 移到 `diagnosis.ability`。
- 将 `Diagnosis*` 根包按 `engine/model/llm/cache/attachment` 拆分，减少前缀依赖。

---

### N13 [P3] 空包、文档旧名、前端重名

**空包**

- `free-harness-agent/src/main/java/com/jujin/harness/agent/memory/` 为空。
- `free-harness-market/src/main/java/com/jujin/harness/market/tools/` 为空。

这两个目录是“曾经计划搬家/清理”的痕迹；git 不跟踪空目录，但工作区/IDE 会看到。直接删除。

**`Cn*` 前缀冗余**

项目只剩 A 股一个市场，但仍有 `CnDiagnosisHandlers`、`CnTrendHandlers`、`CnKLine`、`/api/cn/indicator`。类名可以统一去 `Cn`（`DiagnosisHandlers`/`DiagnosisTrendHandlers`/`KLine`）；API 路径若改，需保留旧路径别名或做版本迁移。`Market.CN` 枚举本身应保留，它表达的是“中国市场”这个值。

**文档旧名**

- [AGENTS.md](AGENTS.md#L183) 仍写 `AnalystMarket`，实际是 `AnalystTechnical`。
- [AGENTS.md](AGENTS.md#L204) 仍列 `tools/ MigrateH2ToSqlite`，实际该包/类已不存在。
- [AGENTS.md](AGENTS.md#L59) 写 `BacktestPlans`，实际是 `BacktestPlan`。
- [docs/strategy-plugin.md](docs/strategy-plugin.md#L78-L105) 仍描述 `BacktestPlans.scored(...)`，代码里没有这个类。
- POM description：market 的“四合一”已过时（现在含 web/mcp/memory/ability），strategy 漏 aigu，diagnosis 用 `Analyst`。

**前端重名**

- [views/ChatView.vue](free-harness-frontend/src/views/ChatView.vue#L1-L5) 是一个 5 行 wrapper，真正实现是 [components/ChatView.vue](free-harness-frontend/src/components/ChatView.vue#L1-L8)；两个文件同名，Vue devtools/自动导入/搜索都会混淆。
- [router/index.ts](free-harness-frontend/src/router/index.ts#L39-L43)：路由 `name: 'agent'` 小写，其他路由 `Home/Chat/Batch/...` 大写；`meta.title` 写成 **“设置”**（复制粘贴遗留），实际是 Agent 页面。
- [api/agent.ts](free-harness-frontend/src/api/agent.ts#L1-L6) 实际是 `/api/tools/invoke` 的 client，叫 `agent.ts` 不如 `tools.ts`。

**建议**

- 删除两个空包。
- 修 AGENTS/docs/POM 旧名；把 `AnalystMarket` 改为 `AnalystTechnical`，删除 `MigrateH2ToSqlite`/`BacktestPlans`。
- 前端：`views/ChatView.vue` → `ChatPage.vue`，`components/ChatView.vue` → `components/chat/ChatPanel.vue`；路由 name 统一 PascalCase，`/agent` 的 title 改为“Agent”；`api/agent.ts` → `api/tools.ts`。

---

## 5. 目标命名规范

### 5.1 领域词汇表（建议写入 `docs/naming-conventions.md` 或 AGENTS）

| 概念 | 唯一词 | 禁止/限制 |
|---|---|---|
| 诊断流水线（内部） | `Diagnosis` | `Analyse`、`Analysis` 不再用于内部类名 |
| 对外诊断 API 词汇 | `Analysis` | 只允许出现在 route/SSE/前端/公开文档，进入内部前映射为 `Diagnosis` |
| 分析师角色 | `Analyst` | 不再用 `AnalystMarket`；统一 `AnalystTechnical` |
| LLM | `Llm`（Java）/`LLM`（文档） | 不用 `LLMClient` 这种全大写类名 |
| K 线 | `KLine` | 不用 `Kline`；URL 仍可用 `/kline` |
| 数据新鲜度 | `Freshness`（唯一枚举） | 不再有 `DataSpec.Freshness` 第二份 |
| 基本面 | `Fundamentals` | 不用 `FinData`/`Financials` 表示同一概念 |
| 标的实体 | `Stock`（`StockIdentity`/`StockInfo`） | `ticker` 只表示原始输入字符串 |
| 持仓 | `Position`（回测）/`Lot`（批次）/`HoldingView`（账户快照） | 不用 `Holding` 表示回测持仓 |
| 成交 | `Order`（意图）/`Trade`（已成交）/`TradeRecord`（持久化） | 不用 `TradeRow` 作为领域名 |
| 策略评分画像 | `ScoringProfile` | `StrategyDef` 不再表示评分权重 |
| 交易行为 | `TradingStrategy` | 不用 `Strategy` 裸名 |
| 策略插件 | `StrategyPlugin` | 不用 `StrategyDescriptor` 表示同一层 |
| 回测装配 | `BacktestAssembly`/`BacktestComponents` | `BacktestPlan` 不再表示二元组 |
| 运行/异步 | `Run`（执行）/`Job`（异步句柄）/`Task`（调度） | 不混用 `BacktestJob`/`BacktestRun` 表示同一对象 |
| 长期记忆 | `LongTermMemory`/`MemoryStore` | `Memory` 不再单独出现 |
| 诊断复盘 | `DiagnosisMemory` | 不与 `MemoryStore` 混称 |
| 对话会话 | `ChatSession` | 不与 `DataSession`/`ConversationSession` 混称 |

### 5.2 后缀职责表

| 后缀 | 只用于 | 反例 |
|---|---|---|
| `Service` | 有注入依赖、有编排/副作用的服务 | `GateService`（静态纯函数） |
| `Rules`/`Policy` | 无状态判定/规则 | `GateService` 可改 `GateRules` |
| `Store` | 持久化/缓存存储 | `LocalDataStore`（读取器）、`PermissionRuleStore`（规则源+watcher） |
| `Client` | 外部 I/O 客户端 | `AgentHttpClient`（门面，可改 `HttpClientFacade`） |
| `Adapter` | 端口/协议的适配器 | 保持 |
| `Handler` | 单个 HTTP endpoint | `Handlers` 工具类 |
| `Api`/`Endpoints` | 一组路由 | 当前 `*Handlers` 可逐步迁移 |
| `Ability` | agent 能力 | `AnalystAnalysisAdapter`（可改 `AnalystAbilityAdapter`） |
| `Module` | 仅 IoC wiring | `AnalysisModule` 实际是 wiring，改名 `DiagnosisModule` |
| `Plugin` | 扩展点 | 保持 |
| `Engine` | 纯计算引擎 | `BatchScoreEngine` 实际是逐股循环，名字可再议 |
| `Runner` | 循环/执行器 | `AgentLoops`（工厂）应为 `AgentRunnerFactory` |
| `Factory` | 构造/装配 | 当前缺这个后缀，导致 `AgentLoops` 这类名字 |
| `Util`/`Utils` | 静态纯函数 | `Texts`、`IndicatorCalc`、`GateService` 应统一 |
| `Config` | 不可变配置 | `BacktestPlan` 不是 config |
| `Request`/`Spec` | 输入规格 | `DataSpec` 可改 `DataRequest` |
| `Result`/`Report` | 输出 | `DiagnosisBrief` 是 formatter，不是 result |

### 5.3 缩写规则

- 两/三字母缩写按“首字母大写 + 其余小写”：`Llm`、`Pm`、`Mcp`、`Cn`、`Api`、`Http`、`Json`、`Sql`、`Id`、`Url`。
- 领域符号 `KLine` 单独规定：K 大写、Line 大写，所有派生类统一。
- 品牌名保持厂商大小写：`HiThink`、`TickFlow`、`Cninfo`。
- `EastMoney` 用全称；若保留 `Em`，则所有公开类统一 `Em*`，不要 `EastMoneyAdapter` + `EmHttp` 混用。
- `Aigu` 作为拼音专名保留，不在类名中写 `AIGU`；文档可写 AIGU。
- 前端 `N*` 前缀只给 naive-ui 包装组件；自定义业务组件用 `ToolApprovalCard`/`ToolTraceCard`，避免让人以为是 naive-ui 内置。

### 5.4 包规则

1. 包名表达**层或 bounded context**，不表达类前缀。
2. 一个包只允许一个主职责；`store` 不放 service/session/readiness，`service` 不放盘。
3. `handler` 统一为 `api`（或 `web`），每个模块最多一个 API 包。
4. `store` 只放持久化/缓存读写；`client` 只放外部 I/O；`adapter` 只放端口适配。
5. 跨域通用件（HTTP、事件、原子写、诊断上下文）进 `common`/`infra`，不要塞进 `market` 根包。
6. `module`/`bootstrap`/`config` 只放装配，不放业务。

---

## 6. 目标包结构

以下不是“必须一次搬完”，而是**最终形状**；分阶段落地。

### 6.1 `free-harness-market`

```text
com.jujin.harness.market
├── model/        Market, Exchange, Board, StockIdentity, StockInfo, KLineBar,
│                 GlobalQuote(→StockQuote), Freshness, DataTopic/DataCategory/DataItem
├── source/       外部 I/O
│   ├── client/   Tencent/Sina/Baidu/HiThink/EastMoney...
│   ├── adapter/  SourceAdapter 实现
│   └── http/     HttpClientFacade
├── store/        KLineStore, FinDataStore(→FundamentalsStore), AccountStore,
│                 cache/, db/（连接/写闸门）
├── collect/      DataCollector, DataBackfillService, *SyncService, PeriodKLineDeriver
├── service/      QuoteService, ValuationService, DataAvailabilityRouter,
│                 MarketDataFacade, DataReadinessService, Sector*Service
├── ability/      QuotesAbility, MarketDataAbility, DataRouterAbility,
│                 PortfolioAbility, InvalidationAbility, MemoryAbility, WebResearchAbility, McpExternalAbility
└── api/          QuoteHandlers, DataOpsHandlers, FactorEventHandlers, SectorHandlers, WatchlistHandlers
```

远期把 `web/mcp/memory` 移到 `free-harness-infra`；`AgentEvent`/`MetricEvent` 移到 `event`/`app.event`。

### 6.2 `free-harness-diagnosis`

```text
com.jujin.harness.diagnosis
├── engine/       DiagnosisGraph(原 AnalyseGraph), DiagnosisExecutor(原 DiagnosisRunService),
│                 PmLoopRunner(原 PmLoopDiagnosis)
├── dag/          PipelineContract, CompletenessGate, DiagnosisInterceptor, NodeOutput, DiagnosisKeys(原 KEY)
├── role/         RoleCatalog, AnalystRegistry, Analyst
├── analyst/      AnalystTechnical..., AnalystPreSearch, AnalystSearchTools(原 Tools)
├── committee/    DebateBullBear, DebateNeutral, DebateRisk, DebateSummarizer,
│                 BiasHunter, ResearchManager
├── node/         CatalystHunter, AssumptionExtractor
├── prompt/       DiagnosisPrompts, RoleSpec, StyleDirectives, PmOutputContract(原 PmContract),
│                 MarketLabels
├── memory/       DiagnosisMemory
├── store/        JsonlDiagnosisStore(原 DiagnosisStoreV2), DiagnosisSearchIndex, DiagnosisSummaryFormatter(原 DiagnosisBrief)
├── ability/      DiagnosisHistoryAbility, ResearchOrchestrationAbility
├── report/       ReportGenerator
├── search/       SearchRouter
└── llm/          LlmClient, HttpLlmClient(原 LlmClientDefault), LlmErrors, LlmAvailability,
                  LlmNumberParser(原 LlmNums)
```

### 6.3 `free-harness-strategy`

```text
com.jujin.harness.strategy
├── scoring/      ScoringProfile(原 StrategyDef), FactorEngine, BatchFactorPipeline,
│                 BatchScoreEngine(可改名 FullMarketScoreEngine), GateRules(原 GateService),
│                 IndustryScoreNormalizer, StockFactors, StockScore, ScoreUtils
├── policy/       TradingStrategy, ExitRule, TimingPolicy, FactorParams
├── adapter/      ScoringSignalProvider, KLineMarketDataAccess
├── plugin/       AiguPlugin, ValuePlugin, MomentumPlugin, GarpPlugin
└── sector/       SectorHeatService（若仍归 strategy）
```

### 6.4 `free-harness-backtest`

```text
com.jujin.harness.backtest
├── engine/       BacktestEngine, BacktestPipeline, BacktestConfig, BacktestResult, BacktestEvent
├── execution/    Broker, DefaultBroker, FillModel, Order, Position
├── portfolio/    BacktestPortfolio(原 PortfolioManager), DailyRecord
├── report/       BacktestMetrics, LiveBacktestMetrics(原 RealTimeMetrics),
│                 BacktestLog(原 BacktestLogger), BacktestResultWriter(原 BacktestSerializer)
├── plugin/       StrategyPlugin, StrategyPluginRegistry, BacktestAssembly(原 BacktestPlan)
└── guard/        BacktestGuard, DrawdownGuard
```

### 6.5 `free-harness-app`

```text
com.jujin.harness.app
├── bootstrap/    Application(原 AgentApp), AppModule, AppConfigLoader(原 AgentConfigLoader),
│                 ConfigResolver(原 ConfigBootstrap), RuntimeInfoService
├── diagnosis/    DiagnosisModule(原 AnalysisModule), DiagnosisRunService, DiagnosisInFlight, api/
├── backtest/     BacktestModule, BacktestRunService(原 BacktestJobService), CalibrationService(原 WeightCalibrationService), api/
├── portfolio/    PortfolioModule, AccountTradingService(原 PortfolioService), api/
├── ops/          OpsModule, DataPackService, MemoryApi, SearchApi, AdminApi
├── chat/         ChatAgent, ChatSessionStore, ChatBlockStore, ChatHitlStore, api/
├── profile/      ProfileGuidanceAgent, InvestorProfile, ConversationSession, api/
├── scheduler/    SchedulerModule, SchedulerAdmin
└── tui/          TuiApplication(原 TuiMain)
```

### 6.6 `free-harness-agent`

```text
com.jujin.harness.agent
├── AgentSpec（从 ability 包上移）
├── ability/      Ability, AnalysisAbility, AbilityRegistry, AnalysisAbilityRegistry
├── tool/         ToolDef, ToolRuntime, PermissionEngine, ToolLoopGuard
├── runner/       AgentRunner, TurnChat, ReviewGate, ReviewPolicy, TokenUsage(原 LlmUsage)
├── review/       LenientReviewPolicy（或按实现命名）
├── prompt/       PromptSections
└── util/         Text(原 Texts)
```

---

## 7. 分阶段改造路线

### Phase 0：零风险（当天）

1. 改 3 个 POM `<name>` 与 description。
2. 删除 `agent/memory`、`market/tools` 空包。
3. 修 AGENTS 的 `AnalystMarket`、`tools/MigrateH2ToSqlite`、`BacktestPlans`；修 `docs/strategy-plugin.md`。
4. 14 处 `Path appDir` → `Path dataRoot`；删除 `DataPackService` 未使用参数、`SectorRSService.baseDir` 未使用字段。
5. 前端 `views/ChatView.vue` → `ChatPage.vue`、`components/ChatView.vue` → `components/chat/ChatPanel.vue`；`/agent` title 改“Agent”。

这些不需要动领域模型，风险最低。

### Phase 1：编译期可验证的内部改名（1-2 天）

1. `AnalysisModule` → `DiagnosisModule`。
2. `AnalyseGraph` → `DiagnosisGraph`。
3. `CnDiagnosisHandlers` → `DiagnosisHandlers`；原 `DiagnosisHandlers` → `BatchDiagnosisHandlers`；`CnTrendHandlers` → `DiagnosisTrendHandlers`。
4. `BatchHandlers` → `BatchScoringHandlers`；`ReplayHandlers` → `DiagnosisReplayHandlers`。
5. `Handlers` → `HandlerSupport`；`Serialization` → `ResponseMapper`；`KEY` → `DiagnosisKeys`。
6. `AgentConfigLoader` → `AppConfigLoader`；`AgentHttpClient` → `HttpClientFacade`；`AgentDatabases` → `AppDatabases`；`AgentEvent` → `NotificationEvent`。
7. `AgentLoops` → `AgentRunnerFactory`；`LlmNums` → `LlmNumberParser`；`LlmReadiness` → `LlmAvailability`.
8. `PmLoopDiagnosis` → `PmLoopRunner`；`PmContract` → `PmOutputContract`.

每一项都是 IDE 全局 rename + 编译验证，不改字符串/DB/路由。

### Phase 2：包搬迁（1 周）

1. `app/analysis` → `app/diagnosis` + `app/backtest` + `app/portfolio` + `app/ops`；handler 跟着域走。
2. `market/store` 拆出 `session`（`DataFetchSnapshot`）、`db`（`AgentDatabases`/`DbWriteGate`）、`readiness`（`DataReadinessService`）。
3. `market/service` 的 Ability 移入 `market/ability`；`PermissionRuleStore` 移入 `market/store`。
4. `diagnosis/persona` 拆 `analyst/` 与 `node/`；`CatalystHunter`/`AssumptionExtractor` 移出 `persona`。
5. `diagnosis/prompt` 的 `RoleCatalog` 移 `diagnosis/role`；`ReportGenerator` 移 `diagnosis/report`；`SearchRouter` 移 `diagnosis/search`；`TokenCounter` 改 `TokenEstimator`。
6. `strategy/runtime` 拆 `policy/`、`adapter/`；`KLineMarketDataAccess` 移 `adapter`，`FactorParams`/`TimingPolicy`/`ExitRule` 移 `policy`。
7. `backtest` 根包拆 `engine/execution/portfolio/report/plugin`；`trade` 包合并或保留为 `execution`。

### Phase 3：领域词汇收敛（2-4 周，需 ADR）

按依赖顺序：

1. `Freshness` 统一（最大语义风险，先写测试）。
2. `Fundamentals` 统一（`FinDataStore` → `FundamentalsStore`；`DataTopic.FINANCIALS` → `FUNDAMENTALS`）。
3. `KLine` 统一（机械但面广；单独 PR，不混行为改动）。
4. `GlobalQuote` → `StockQuote`；`Ticker*` → `StockCode*`（保留 ticker 仅作原始输入）。
5. `Portfolio/Position/Lot/Holding/Trade/Order` glossary 落地；先改文档和 DTO，再改账户/回测实现。
6. `StrategyDef` → `ScoringProfile`；`BacktestPlan` → `BacktestAssembly`；`StrategyDescriptor` → `StrategyProvider`（或合并）。
7. `DiagnosisStoreV2` → `JsonlDiagnosisStore`；`LlmClientDefault` → `HttpLlmClient`；`DiagnosisFreshness` → `DiagnosisFingerprint`；`DiagnosisBrief` → `DiagnosisSummaryFormatter`.

Phase 3 每一项都必须单独 PR、单独回归；不要和功能改动混在一起。

---

## 8. Rename 映射表

> 风险：L = 编译期可验证，不改契约；M = 涉及 API/文档/测试；H = 涉及持久化/公共 ID/语义。  
> 所有 rename 都必须先查字符串引用，不能只靠 IDE 类重命名。

| 旧名 | 新名 | 范围 | 风险 | 备注 |
|---|---|---|---|---|
| `Freeway :: Harness :: Data` | `Market Data` | POM | L | 无运行时影响 |
| `Freeway :: Harness :: Analyst` | `Diagnosis` | POM | L | 与 artifact 对齐 |
| `Freeway :: Harness :: Stock Picking` | `Strategy` | POM | L | 与 artifact 对齐 |
| `AnalysisModule` | `DiagnosisModule` | app | L/M | 路由不变 |
| `AnalyseGraph` | `DiagnosisGraph` | diagnosis | L | 英式拼写统一 |
| `CnDiagnosisHandlers` | `DiagnosisHandlers` | app | L/M | 仅 CN，去掉前缀 |
| `DiagnosisHandlers` | `BatchDiagnosisHandlers` | app | L/M | 它其实只做批量/rerun/dag |
| `CnTrendHandlers` | `DiagnosisTrendHandlers` | app | L | 去掉 Cn |
| `BatchHandlers` | `BatchScoringHandlers` | app | L | 与 batch diagnosis 区分 |
| `ReplayHandlers` | `DiagnosisReplayHandlers` | app | L | 路由 `/api/backtest/{code}` 不变 |
| `Handlers` | `HandlerSupport` | app | L | 工具类，不是路由组 |
| `Serialization.Serialize` | `ResponseMapper` | app | L | 删除动词嵌套 |
| `KEY` | `DiagnosisKeys` | diagnosis | L | 字符串值不变 |
| `Tools`（persona） | `AnalystSearchTools` | diagnosis | L | 明确职责 |
| `AgentConfigLoader` | `AppConfigLoader` | app | L | 应用配置，不是 agent |
| `AgentHttpClient` | `HttpClientFacade` | market | L | 通用 HTTP 门面 |
| `AgentDatabases` | `AppDatabases` | market | L | 连接注册表 |
| `AgentEvent` | `NotificationEvent` | market/app | M | SSE 类型字符串不变 |
| `AgentLoops` | `AgentRunnerFactory` | diagnosis | L | 工厂后缀 |
| `LlmNums` | `LlmNumberParser` | diagnosis | L | 明确职责 |
| `LlmReadiness` | `LlmAvailability` | diagnosis | L | 可用性，不是 readiness 值 |
| `PmLoopDiagnosis` | `PmLoopRunner` | diagnosis | L/M | 与 `Diagnosis` 领域词区分 |
| `PmContract` | `PmOutputContract` | diagnosis | L | 与 `PipelineContract` 区分 |
| `DiagnosisFreshness` | `DiagnosisFingerprint` | diagnosis | L | 缓存键不是新鲜度 |
| `DiagnosisBrief` | `DiagnosisSummaryFormatter` | diagnosis | L | formatter |
| `DiagnosisStoreV2` | `JsonlDiagnosisStore` | diagnosis | L/M | 去掉版本号 |
| `LlmClientDefault` | `HttpLlmClient` | diagnosis | L | 实现具体化 |
| `KlineStore` | `KLineStore` | market | L/M | 与 `KLineBar` 统一 |
| `IndexKlineStore` | `IndexKLineStore` | market | L | 同上 |
| `KlineIngestService` | `KLineIngestService` | market | L | 同上 |
| `KlineMarketDataAccess` | `KLineMarketDataAccess` | strategy | L | 同上 |
| `PeriodKlineDeriver` | `PeriodKLineDeriver` | market | L | 同上 |
| `DataService` | `MarketDataFacade` | market | L/M | 消费端门面 |
| `LocalDataStore` | `CachedDataReader` | market | L | 不是 Store |
| `DataSession` | `DataFetchSnapshot` | market | L/M | 一次抓取快照 |
| `DataSpec` | `DataRequest` | market | L/M | 移到 model |
| `DataRouter` | `DataAvailabilityRouter` | market | L | 与 HTTP 路由区分 |
| `DataReadinessChecker` | `DataReadinessService` | market | L | 只读服务 |
| `PermissionRuleStore` | 不改名，仅移动 | market | L | 从 service 移到 store；它确实是规则存储 |
| `InvalidationTracker` | `InvalidationLedger` | market | L/M | 它是账本 |
| `BacktestJobService` | `BacktestRunService` | app | L/M | 与 `BacktestRunStore` 对齐 |
| `BacktestRunStore` | `BacktestRunRepository` | market | L/M | 统一 run 词 |
| `BacktestPlan` | `BacktestAssembly` | backtest | M | 不是 plan |
| `StrategyDef` | `ScoringProfile` | strategy | H | 影响全部策略与缓存 key，慎重 |
| `StrategyDescriptor` | `StrategyProvider` | strategy | M | 或合并进 `StrategyPlugin` |
| `PortfolioManager` | `BacktestPortfolio` | backtest | H | 先文档/测试，后改名 |
| `PortfolioService` | `AccountTradingService` | app | H | 与回测区分 |
| `GlobalQuote` | `StockQuote` | market | M | 仍是 CN 单市场 |
| `FinDataStore` | `FundamentalsStore` | market | M | 统一 `Fundamentals` |
| `WeightCalibrationService` | `ParameterCalibrationService` | app | M | 实际是任意旋钮网格搜索 |
| `views/ChatView.vue` | `ChatPage.vue` | frontend | L | 消除同名 |
| `components/ChatView.vue` | `components/chat/ChatPanel.vue` | frontend | L | 同上 |
| `api/agent.ts` | `api/tools.ts` | frontend | L | 实际是 tools/invoke |

---

## 9. 不能改的名字与兼容边界

命名改造最容易出事的地方不是类名，而是**字符串契约**。以下内容不应该跟类名一起改，除非有迁移/别名：

### 9.1 角色/工具/FlowContext

- `RoleCatalog` 的角色 id：`analyst_technical`、`pm`、`manager`、`observer` 等。  
  这些进入 DAG 节点、账本、`ask_analyst` 参数、`ctx` 键；改名会破坏历史记录和 prompt。
- 工具名：`ask_analyst`、`get_quote`、`resolve_data`、`web_search`、`memory_search` 等。  
  这些是 LLM 工具面契约；类名可以改，工具名字符串不能改。
- FlowContext 键字符串：`KEY.CODE` 的值 `"code"`、`"llm_pm_*"`、`"error_*"` 等；`_fingerprint`、`investStyle`、`orchestration` 等 JSONL 字段。  
  类 `KEY` 可以改 `DiagnosisKeys`，字符串值必须保持不变。

### 9.2 存储/文件

- SQLite 表/列：`kline_daily`、`factor_daily`、`data_coverage`、`backtest_runs`、`calibration_proposals`、`account_watchlist`、`portfolio_holdings`、`portfolio_trades`。
- 文件布局：`diagnosis/history/{market}_{code}.jsonl`、`diagnosis/index/{market}_{style}.jsonl`、`sessions/sess_*.json`、`accounts/{id}.db`。
- 缓存 JSONL schema header（`{"__schema":"..."}`）与行字段。

### 9.3 API/SSE/前端

- 路由：`/api/analysis/*`、`/api/backtest/*`、`/api/portfolio/*`、`/api/memory/*`、`/api/chat/*`。  
  类可以改名，路径不要在同一 PR 改；若要改，走 API version + 前端同步。
- SSE 类型字符串：`analysis:start`、`analysis:done`、`analysis:failed`、`collect:*`、`tool`、`delta`、`usage`、`result`、`error`。  
  `AgentEvent` 改 `NotificationEvent` 时，`type` 字符串保持原样。
- 前端路由 name / meta：可以改，但要同步 `router` 与测试；`/agent` 的 title 是明确 bug，应改。
- `ChatResponse` JSON 形状、`ToolTraceResponse` 字段、`InvokeResult` 字段。

### 9.4 配置

- `LLM_API_KEY`、`DEEPSEEK_API_KEY`、`HARNESS_DATA_DIR`、`HARNESS_APP_DIR`、`HITHINK_FINANCE_API_KEY`、`MCP_APPROVAL`、`DIAGNOSIS_*` 等外部键。
- `dataRoot` 是**内部 IoC binding id**，可以改名；但 `HARNESS_DATA_DIR` 是外部契约，不能跟着改。
- `appDir` 参数改名是纯内部编译期改动，可以安全做；不要把它和 `HARNESS_APP_DIR` 混为一谈。

### 9.5 兼容策略

- **角色 id**：`RoleCatalog.normalizeLegacy` 已存在；保留旧 id 到新 id 的别名，读侧归一，写侧只写新 id。
- **类名**：内部类无兼容负担；如果类被外部插件/脚本按 FQN 引用（如 `StrategyPlugin` 实现），先加 `@Deprecated` 的转发类，再迁移。
- **常量**：`KEY` 改 `DiagnosisKeys` 时保留 `KEY` 作为 `@Deprecated` 别名类，避免测试/外部代码一次性断裂。
- **文档**：每个 rename PR 同时更新 AGENTS/README/`docs/` 的类名；不要留“旧名 + 新名”两份状态。

---

## 10. 验收与 CI 门禁

### 10.1 每个 rename PR 的最小门禁

```bash
mvn -q clean package -DskipTests -pl free-harness-app -am
mvn -q -pl free-harness-app -am \
  -Dtest='GraphTaskBindingContractTest,DiagnosisPipelineContractTest,AgentConfigLoaderTest,DataLayoutTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
cd free-harness-frontend && npx vue-tsc -b
```

补充：

- `rg` 检查旧名残留（类名/FQN/字符串），但**不要**把持久化字段/路由/工具名当旧名清掉。
- 对涉及 `RoleCatalog`/`KEY`/`PipelineContract` 的改动，额外跑 `RoleCatalogTest`、`PmContractTest`、`DiagnosisHistoryRoundTripTest`。
- 对涉及持久化 key 的改动，跑 `DiagnosisStoreV2Test`、`DiagnosisHistoryRoundTripTest`、`KlineAdjustConsistencyTest`。

### 10.2 命名规则的可执行化

不建议用“源码正则扫描测试”去强制所有命名（易误伤、维护成本高）。建议：

1. 在 `docs/naming-conventions.md` 写规则 + 正反例。
2. 用 **ArchUnit**（可后续引入）约束包依赖与后缀：
   - `..service..` 不得依赖 `..handler..`；
   - `..store..` 不得依赖 `..service..`；
   - `..ability..` 只能依赖 `..agent..` 的 SPI；
   - `*Module` 只能在 `..app..` 或各模块 wiring 包。
3. 代码评审 checklist：新增类必须回答“它的后缀为什么是 Service/Store/Client/Adapter/Handler/Ability/Module？”
4. 对重命名 PR 加 `renamed:` 标签，要求单独提交，不混行为改动。

---

## 11. 值得保留的好命名

- **`RoleCatalog`**：角色 id 单源、alias 归一、DAG/ABILITY/ask 参数三派生的设计是对的；只需要从 `prompt` 移到 `diagnosis.role`。
- **`ToolDef` / `ToolRuntime` / `PermissionEngine` / `ToolLoopGuard`**：名词角色清晰，后缀准确。
- **`PipelineContract` / `CompletenessGate`**：从名字能看出是 DAG 契约/完整性门。
- **`PromptSections`**：段落装配语义明确。
- **`QuoteService` / `ValuationService` / `TradingCalendar` / `AtomicWrite`**：名字与职责一致。
- **`BacktestGuard` / `DrawdownGuard`**：`Guard` 后缀准确，行为可猜。
- **`StrategyPlugin` / `StrategyPluginRegistry`**：扩展点命名清晰；问题在它旁边的 `StrategyDef`/`StrategyDescriptor`。
- **`Market` / `Exchange` / `Board` / `StockIdentity` / `StockInfo`**：领域值对象命名稳定。
- **`KLineBar`**：只要统一 `KLine` 拼写，它就是好名字。
- **`AnalysisAbility`**：作为 agent 的“可追问能力”是准确的；问题在 `AnalysisModule` 借用了同一个词。

---

## 附录：盘点与证据

### A.1 盘点数字

- 6 个 Maven 模块，364 个主 Java 文件，约 6.1 万行主代码。
- 顶层类后缀：`Service` 29、`Handlers` 23、`Client` 16、`Adapter` 19、`Store` 15、`Ability` 13、`Module` 8、`Engine` 5、`Plugin` 5。
- `KLine` 文件 9 个 / 标识符 23 个；`Kline` 文件 5 个 / 标识符 15 个。
- `Path appDir` 参数 14 处；`Path baseDir` 16 处；`@Inject("dataRoot")` 11 处。
- 含该词的文件数：`Analysis` 13、`Analyse` 19、`Analyst` 39、`Diagnosis` 68、`Diagnostic` 5（用于说明词汇分散，不等同于类数）。
- 空包：`agent/memory`、`market/tools`。

### A.2 关键证据位置

| 主题 | 文件 |
|---|---|
| POM display name | [diagnosis/pom.xml](free-harness-diagnosis/pom.xml#L14)、[market/pom.xml](free-harness-market/pom.xml#L14)、[strategy/pom.xml](free-harness-strategy/pom.xml#L14) |
| app 四域拼盘 | [AnalysisModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/AnalysisModule.java#L44)、[BacktestModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/BacktestModule.java#L34)、[PortfolioModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/PortfolioModule.java#L19)、[OpsModule.java](free-harness-app/src/main/java/com/jujin/harness/analysis/OpsModule.java#L27) |
| 诊断词混用 | [AnalyseGraph.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/AnalyseGraph.java)、[AnalysisAbility.java](free-harness-agent/src/main/java/com/jujin/harness/agent/ability/AnalysisAbility.java#L14)、[AnalystRegistry.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/AnalystRegistry.java#L21)、[RoleCatalog.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/prompt/RoleCatalog.java#L7-L33) |
| 两套 Freshness | [Freshness.java](free-harness-market/src/main/java/com/jujin/harness/market/Freshness.java#L17)、[DataSpec.java](free-harness-market/src/main/java/com/jujin/harness/market/spi/DataSpec.java#L23)、[DiagnosisFreshness.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisFreshness.java#L41) |
| dataRoot/appDir | [DataModule.java](free-harness-market/src/main/java/com/jujin/harness/market/DataModule.java#L100-L109)、[UserProfileStore.java](free-harness-app/src/main/java/com/jujin/harness/profile/UserProfileStore.java#L25)、[DataPackService.java](free-harness-app/src/main/java/com/jujin/harness/analysis/DataPackService.java#L31-L34) |
| Data 四层 | [DataService.java](free-harness-market/src/main/java/com/jujin/harness/market/service/DataService.java#L34)、[DataFeed.java](free-harness-market/src/main/java/com/jujin/harness/market/DataFeed.java#L25)、[DataRouter.java](free-harness-market/src/main/java/com/jujin/harness/market/service/DataRouter.java#L36)、[LocalDataStore.java](free-harness-market/src/main/java/com/jujin/harness/market/store/LocalDataStore.java#L39)、[DataSession.java](free-harness-market/src/main/java/com/jujin/harness/market/store/DataSession.java#L37) |
| KLine/Kline | [KLineBar.java](free-harness-market/src/main/java/com/jujin/harness/market/KLineBar.java)、[KlineStore.java](free-harness-market/src/main/java/com/jujin/harness/market/store/KlineStore.java)、[IndexKLineCollector.java](free-harness-market/src/main/java/com/jujin/harness/market/collector/IndexKLineCollector.java)、[IndexKlineStore.java](free-harness-market/src/main/java/com/jujin/harness/market/store/IndexKlineStore.java) |
| Portfolio/Position | [PortfolioManager.java](free-harness-backtest/src/main/java/com/jujin/harness/backtest/PortfolioManager.java)、[PortfolioService.java](free-harness-app/src/main/java/com/jujin/harness/analysis/PortfolioService.java#L56)、[PortfolioAbility.java](free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java)、[Position.java](free-harness-backtest/src/main/java/com/jujin/harness/backtest/Position.java)、[AccountStore.java](free-harness-market/src/main/java/com/jujin/harness/market/store/AccountStore.java#L58-L67) |
| Strategy 五层 | [StrategyDef.java](free-harness-strategy/src/main/java/com/jujin/harness/strategy/StrategyDef.java#L14)、[StrategyPlugin.java](free-harness-backtest/src/main/java/com/jujin/harness/backtest/StrategyPlugin.java#L9)、[StrategyDescriptor.java](free-harness-strategy/src/main/java/com/jujin/harness/strategy/runtime/StrategyDescriptor.java#L15)、[TradingStrategy.java](free-harness-strategy/src/main/java/com/jujin/harness/strategy/runtime/TradingStrategy.java#L22)、[BacktestPlan.java](free-harness-backtest/src/main/java/com/jujin/harness/backtest/BacktestPlan.java#L4) |
| 通用后缀 | [Handlers.java](free-harness-app/src/main/java/com/jujin/harness/analysis/handler/Handlers.java#L26)、[Serialization.java](free-harness-app/src/main/java/com/jujin/harness/analysis/handler/Serialization.java#L13-L18)、[KEY.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/dag/KEY.java#L20)、[Tools.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/persona/Tools.java#L9)、[GateService.java](free-harness-strategy/src/main/java/com/jujin/harness/strategy/GateService.java#L12) |
| Agent 前缀 | [AgentEvent.java](free-harness-market/src/main/java/com/jujin/harness/market/AgentEvent.java#L8)、[AgentHttpClient.java](free-harness-market/src/main/java/com/jujin/harness/market/http/AgentHttpClient.java#L31)、[AgentConfigLoader.java](free-harness-app/src/main/java/com/jujin/harness/app/AgentConfigLoader.java#L49)、[AgentDatabases.java](free-harness-market/src/main/java/com/jujin/harness/market/store/AgentDatabases.java#L19) |
| 版本/实现后缀 | [DiagnosisStoreV2.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/DiagnosisStoreV2.java#L45)、[LlmClientDefault.java](free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/LlmClientDefault.java#L33) |
| 文档旧名 | [AGENTS.md](AGENTS.md#L59)、[AGENTS.md](AGENTS.md#L183)、[AGENTS.md](AGENTS.md#L204)、[docs/strategy-plugin.md](docs/strategy-plugin.md#L78-L105) |
| 前端重名 | [views/ChatView.vue](free-harness-frontend/src/views/ChatView.vue#L1-L5)、[components/ChatView.vue](free-harness-frontend/src/components/ChatView.vue#L1-L8)、[router/index.ts](free-harness-frontend/src/router/index.ts#L39-L43)、[api/agent.ts](free-harness-frontend/src/api/agent.ts#L1-L6) |

### A.3 不能动的契约（速查）

- 角色 id：`analyst_technical`、`analyst_fundamentals`、`analyst_sentiment`、`analyst_news`、`analyst_policy`、`analyst_lockup`、`analyst_hot_money`、`manager`、`assumptions`、`observer`、`catalyst`、`plan`、`trader`、`pm`。
- 工具名：`ask_analyst`、`get_quote`、`get_valuation`、`resolve_data`、`ensure_data`、`web_search`、`memory_search`、`mcp_*`。
- FlowContext 键：`KEY.*` 的字符串值、`_fingerprint`、`investStyle`、`orchestration`、`failedNodes`、`degraded`。
- DB/文件：`kline_daily`、`factor_daily`、`fin_data`、`data_coverage`、`backtest_runs`、`calibration_proposals`、`diagnosis/history/*.jsonl`、`sessions/sess_*.json`。
- API/SSE：`/api/analysis/*`、`/api/backtest/*`、`/api/portfolio/*`、`/api/memory/*`、`analysis:*`、`collect:*`、`tool/delta/usage/result/error`。
- 配置：`LLM_*`、`HARNESS_*`、`HITHINK_*`、`MCP_*`、`DIAGNOSIS_*`。

---

*报告结束。*
