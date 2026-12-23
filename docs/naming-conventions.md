# 命名规范（2026-11-18 命名审计落地）

> 审计来源：AUDIT-NAMING-2026-11-18（已清理，见 git 历史）。
> 本文档是**现状规范**：新代码必须遵守；历史遗留名以「改造路线」里的阶段逐步收敛。

## 1. 领域词汇表（一个概念一个词）

| 概念 | 唯一词 | 禁止/限制 |
|---|---|---|
| 诊断流水线（内部） | `Diagnosis` | `Analyse`/`Analysis` 不再用于内部类名（`DiagnosisGraph`/`DiagnosisModule` 已落地） |
| 对外诊断 API 词汇 | `Analysis` | 只允许出现在 route（`/api/analysis/*`）、SSE 类型（`analysis:*`）、前端、公开文档；进入内部前映射为 `Diagnosis` |
| 分析师角色 | `Analyst` | 统一 `AnalystTechnical`；禁用 `AnalystMarket` |
| 分析型能力 id | snake_case | `analyst_technical` 等；注册 key = ability id，不再用连字符 |
| LLM | `Llm`（Java）/ `LLM`（文档） | 不用 `LLMClient` 全大写类名 |
| K 线 | `KLine` | 不用 `Kline`（类/方法名已统一）；URL 仍用小写 `/kline`、表名仍用 `kline_*` |
| 数据新鲜度类别 | `DataRequest.Freshness`（唯一 Freshness 命名） | 查询容忍档位叫 `FreshnessTolerance`（原根包 `Freshness`），不再与之同名 |
| 基本面 | `Fundamentals` | 不用 `FinData`/`Financials` 表示同一概念（`FundamentalsStore` 已落地） |
| 标的实体 | `Stock`（`StockIdentity`/`StockInfo`） | `ticker` 只表示原始输入字符串 |
| 持仓 | `Position`（回测，execution 包）/ `Lot`（FIFO 批次）/ `Holding`（账户快照） | 三层语义不得混用 |
| 成交 | `Order`（意图）/ `Trade`（已成交）/ `TradeRow`（持久化行） | — |
| 策略评分画像 | `ScoringProfile` | 不表达交易行为 |
| 交易行为 | `TradingStrategy` | — |
| 策略插件 | `StrategyPlugin` / `StrategyProvider` | 扩展点与暴露层 |
| 回测装配 | `BacktestAssembly` | 二元组（provider + portfolio），由 `StrategyProvider.create` 产出 |
| 运行/异步/调度 | `Run`（执行）/ `Job`（异步句柄）/ `Task`（调度任务） | `BacktestRunService` + `BacktestRunRepository` 已统一 run 词 |
| 长期记忆 | `MemoryStore` | — |
| 诊断复盘 | `DiagnosisMemory` | 不与 `MemoryStore` 混称 |
| 对话会话 | `ChatSessionStore` | 不与 `DataFetchSnapshot`（抓取快照）混称 |
| 数据目录 | `HOME`（固定 `~/.free-harness`）/ `APP_DIR`（探测）/ `DATA_DIR`（`HARNESS_DATA_DIR` 或 `<APP_DIR>/data`） | `DataLayout.homeDir()/appDir()/dataDir()`；唯一可配 env = `HARNESS_DATA_DIR`（旧 `HARNESS_APP_DIR` 已删除） |

## 2. 后缀职责表

| 后缀 | 只用于 | 反例（已修/待修） |
|---|---|---|
| `Service` | 有注入依赖、有编排/副作用的服务 | `GateRules`（静态纯函数，2026-11-19 已改名） |
| `Store` | 持久化/缓存存储 | `CachedDataReader`（原 `LocalDataStore`，已正名） |
| `Client` | 外部 I/O 客户端 | `HttpClientFacade`（门面，已修） |
| `Adapter` | 端口/协议适配器 | — |
| `Handler` | 单个 HTTP endpoint 或一组路由 | `HandlerSupport`（工具类，已修——原 `Handlers`） |
| `Ability` | agent 能力 | — |
| `Module` | 仅 IoC wiring | `DiagnosisModule`（已修——原 `AnalysisModule`） |
| `Plugin` | 扩展点 | — |
| `Engine` | 纯计算引擎 | — |
| `Runner` | 循环/执行器 | `AgentRunnerFactory`（工厂后缀，已修——原 `AgentLoops`） |
| `Mapper` | 请求/响应形状映射 | `ResponseMapper`（已修——原 `Serialization.Serialize` 名词包动词） |
| `Keys` | 键常量类 | `DiagnosisKeys`（已修——原 `KEY`；字符串值不变） |
| `Support` | 同包工具支撑类 | `HandlerSupport`（已修） |

## 3. 缩写规则

- 两/三字母缩写：首字母大写 + 其余小写（`Llm`、`Pm`、`Mcp`、`Api`、`Http`、`Json`、`Sql`、`Id`）。
- 领域符号 `KLine` 单独成规：K 与 Line 均大写，所有派生类/方法统一（`KLineStore`、`loadKLine`）。
- 品牌名保持厂商大小写：`HiThink`、`TickFlow`、`Cninfo`。
- `EastMoney` 用全称（`Em*` 缩写仅限既有内部件，不扩散）。
- `Aigu` 拼音专名保留；文档可写 AIGU。
- 前端 `N*` 前缀只给 naive-ui 包装组件。

## 4. 包规则

1. 包名表达层或 bounded context，不表达类前缀。
2. 一个包只允许一个主职责（`store` 不放 service/session/readiness；`service` 不放盘）。
3. handler 统一为 `handler` 包，每模块最多一个 API 包（现状：`market/handler`、`app.diagnosis/handler`、`app.backtest/handler`、`app.portfolio/handler`、`app.ops/handler`、`chat/handler`）。
4. 跨域通用件（HTTP、事件、原子写）不塞 `market` 根包（拆 `infra` 属 Phase 2）。

## 5. 不能动的名字（字符串契约）

改名只动**标识符**，不动**字符串契约**。以下值在任何 rename 中保持不变：

- 角色 id：`analyst_technical`、`manager`、`observer`、`catalyst`、`assumptions`、`plan`、`trader`、`pm` 等（RoleCatalog 真源）。
- 工具名：`ask_analyst`、`get_quote`、`get_valuation_history`、`data_status`、`web_search`、`memory_search`、`mcp_*`。
- FlowContext 键**值**：`DiagnosisKeys.*` 的字符串值、`_fingerprint`、`investStyle`、`orchestration`、`failedNodes`、`degraded`。
- DB 表/列：`kline_daily`、`factor_daily`、`fin_data`、`data_coverage`、`backtest_runs`、`calibration_proposals`、`portfolio_holdings`、`portfolio_trades`。
- 文件布局：`diagnosis/history/*.jsonl`、`diagnosis/index/*.jsonl`、`sessions/sess_*.json`、`accounts/{id}.db`。
- 路由：`/api/analysis/*`、`/api/backtest/*`、`/api/portfolio/*`、`/api/memory/*`、`/api/chat/*`。
- SSE 类型：`analysis:*`、`collect:*`、`tool`/`delta`/`usage`/`result`/`error`。
- 配置键：`LLM_*`、`HARNESS_*`、`HITHINK_*`、`MCP_*`、`DIAGNOSIS_*`。

## 6. 包结构现状（2026-11-18 Phase 2 落地后）

- `app` 模块按域拆包：`app.diagnosis` / `app.backtest` / `app.portfolio` / `app.ops`（各带 `handler/`），
  跨域 HTTP 支撑在 `app.web`（HandlerSupport/ResponseMapper）。
- `diagnosis` 模块：`role/`（RoleCatalog/AnalystRegistry/Analyst SPI）、`analyst/`（7 分析师+模板+适配）、
  `node/`（CatalystHunter/AssumptionExtractor）、`report/`、`search/`、`ability/`。
- `market` 模块：数据请求规格 `model.DataRequest`；能力集中在 `ability/`；库连接在 `store/db/`。
- `strategy` 模块：`policy/`（TradingStrategy/ExitRule/TimingPolicy/FactorParams）、`adapter/`
  （ScoringSignalProvider/KLineMarketDataAccess）、`plugin/`（StrategyProvider）。
- `backtest` 模块：`engine/` / `execution/` / `portfolio/` / `report/` / `plugin/` / `guard/`。
- `free-harness-infra`：web/mcp/memory 已独立成模块（2026-11-18 落地），依赖 `agent ← market ← infra ← diagnosis/strategy/backtest ← app`。

## 7. 新类命名 checklist

1. 后缀为什么是 Service/Store/Client/Adapter/Handler/Ability/Module/Runner/Mapper？（对不上表 2 就换名）
2. 这个词在词汇表（表 1）里是否已有唯一归属？同义词（Analyse/Analysis/FinData/…）禁止新造。
3. 是否携带实现细节/版本号（`Default`/`V2`/`Impl`）？仅当确需区分实现时允许，且要有更具体的名字（对照 `DiagnosisStoreV2` → Phase 3 改 `JsonlDiagnosisStore`）。
4. 改名 PR 单独提交（`renamed:` 标签），不混行为改动；门禁 = 全模块编译 + 契约测试 + `vue-tsc`。
