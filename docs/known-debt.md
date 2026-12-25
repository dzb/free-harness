# 已知债务

> 记录已知但不阻塞当前正确性的工程债务。这里不是待办清单的替代；新增债务请写清触发条件、影响和退出条件。历史变更见 `CHANGELOG.md`。
>
> 最近更新：2026-12-25。

详见 [全仓架构审计与收敛（2026-12-23）](architecture-audit-2026-12-23.md) §3。

## 未决

- **market.db 事务排他竞争**（2026-12-21 排查，2026-12-25 复核；v0.1.17 已部分缓解）：freeway `DatabaseImpl.transaction()` 按实例排他——事务活跃期间其他线程对同一 `Database` 的**任何** DB 调用（含只读）被 `checkNoForeignTransaction` 立即拒绝。`DataCollector.parallelCollect`（PARALLELISM=8）每只股票写入各开一个事务，与并发读者互斥。**已缓解**：v0.1.17 起 `KLineStore` / `FundamentalsStore` 的公开读入口在非事务上下文改走 `BatchReadPool` 的同文件私有连接池，`get_macro` / `MacroStore` 读也走该池；原来高频命中的 `latestDate` / `amountMap` / `coverageRows` / `queryHistory` 等不再撞主池事务。**仍未退出**：尚未迁入读池的共享 `Database` 读取（如 `IndexKLineStore`、`CorporateEventStore`、`ResearchReportStore`、`AdjustmentFactorStore` 直读、`MemoryStore`、`DocumentChunkStore` 等）、事务内回退读以及写路径自身的读仍暴露；采集运行期间（尤其启动 tick 与补采/陈旧采集重叠）仍可能触发 `SqlException: Another thread holds an active transaction`。**已知影响**：`pre_market` 失败后当天不重跑（`markRun` 在提交执行之前调用）→ 当日基本面刷新丢失，需手动 `POST /api/scheduler/trigger/pre_market` 补；失效票跳过（下轮重试）；采集 worker 跳过该股（WARN，下轮重试，无数据损坏）。**退出条件**：把剩余读路径逐个接入读池/显式可重试的 DbContention；或采集窗口内推迟调度 tick；失败任务是否允许当天补跑（`markRun` 语义）一并决策。

2026-12-23 审计的 KD-01～KD-10 已清；编号只用于追踪，不是执行顺序，每项按触发条件决定是否进入下一轮。



## 已清记录（2026-12-23 P3 收尾）
- **KD-09 文档/版本门禁**：新增 `scripts/check_doc_gates.py`（check-structure 第 11 组）——文档里的 API 路径与 `Route.*` 字面量对拍（组展开/前缀/外部示例 allowlist）、DAG 节点/角色/analytics 数据集计数从源解析对拍、全部 jeno.toml/package(-lock)/CHANGELOG/AGENTS 版本 marker 对拍。


- **KD-10 MCP >100 代理的逐工具 ASK 边界**：`ToolRuntime.dispatchNested` 在 inner 预检 ASK（非仅 HEAVY 缺省）时抛 `PendingApprovalException` 带只读/alwaysAsk 元数据；AgentRunner 在当前外层批准已消耗后生成新的 `Suspended`（`NESTED_CONTINUATION` + `NESTED_APPROVAL` 合成批次，内层卡片 callId=`parent#nested`）。 resumes 时以 `nestedApprovalKey` 绑定 inner 审批，支持批准/拒绝/参数修改/备注/remember，外层批准不绕过显式 ASK；不丢失已完成的批次消息和预算，继续用原 callId 完成 tool 消息。
## 已清记录（2026-12-23 P2 收尾）

- **KD-07 鉴权未路由级声明**：删除 84 处 handler 手写 `AdminAuth.require*` 与旧 require/requireStrict 语义；`ApiAuthFilter` 成为唯一 `/api/**` 鉴权入口（loopback 信任 / 非 loopback token），handler 只做业务；结构门禁禁止 handler 再调用 AdminAuth.require*，鉴权回归迁到 filter。
- **KD-08 kernel/market 配置单源**：`CollectSettings` 迁至 `market.collect`；`CollectSettingsApplier` 的 `@Symbol` 默认值改为引用常量；DeepSeek base/model 默认只在 `LlmProviders` 定义，`LlmRuntimeConfig`/`HttpLlmClient`/setup 回退共用；`scripts/tool-versions.env` 为 jeno toolchain 单一来源，build.sh/CI 引用，结构门禁禁止重复字面量。
- **KD-06 巨型类拆分（触发式收口）**：抽出 `ScoreCacheStore`（ScoringSignalProvider 735 行）、`SchedulerTasks`（SchedulerModule 475 行）、`ChatPrompts`（ChatAgent 2203 行，prompt 契约有独立测试）；2026-12-24 再抽 `ChatDiagnosisCommands`（ChatAgent 2203→1932 行：quick/深度诊断路由、结果记录、异步补写）。以后加功能先在对应交接点继续抽协作者，不做全量大爆炸。
- **KD-04 策略装配/评分门禁重复**：`StrategyScoringPolicy` 由 `TradingStrategy` 能力位构造（profile 兼容工厂仅给旧调用/测试）；`ScoringSignalProvider`、`BatchFactorPipeline`、`BatchScoreEngine` 共用同一 policy，删除 profile-specific gate/BSE/标准化分支；`BatchDiagnosisService` 经插件 registry 取 policy。`StrategyPlanFactory` 统一策略构造/评分源/组合/override/custom scoring/warmPanels，`BacktestRunService`、`ParameterCalibrationService`、`SchedulerModule` 及 `StrategyProvider.create` 共用，宿主不再按 `value`/id 猜参数。
- **KD-05 StockScore DTO 与未知策略语义**：新增 `StockScoreCodec` 单字段表 + strict 解码，JSONL 与 analytics `ScoreCacheEntry` 共用；`StockScore.toJson/fromJson` 委托 codec；`ScoringProfile.require` 在 `StockScore.compositeFor` 与评分入口 fail-fast，不再把未知 profile 静默当 VALUE。

## 已清记录（2026-12-23 P1 收尾）

- **KD-01 诊断直调路径与运行生命周期**：batch/compare/report refresh 统一 `DiagnosisRunService.runFresh`；批量 skip 走 `DiagnosisTodayPolicy`，HTTP/Tool 同口径且 canonical mode；`DiagnosisProgressRegistry.tryBegin` 成为唯一 single-flight+progress run 状态，`DiagnosisInFlight` 为兼容 facade；service 是唯一 lease 所有者，quick/DAG 成功统一发一次 result 事件；三个 fresh 入口均落账本。
- **KD-02 ToolRuntime RunScope**：guard/aborted/abandoned workers 归入每 run 的 `RunState`；删除 static ABANDONED 与所有 resetRun；AgentRunner.run/resume 自动 begin/close；独立 dispatch 入口显式 scope；补跨 scope abandoned worker 隔离测试。
- **KD-03 outcome 分类**：`AgentRunner` 不再含业务特定错误文案/领域 prompt 例子；业务错误生产者（`ask_analyst`、`get_indicator`）返回 `ToolReply.error(..., ToolErrorKind)`；legacy 文本分类收口到 `ToolErrorClassifier.legacyOutcomeFailed`，非 legacy 只看显式 status/errorKind；新增 AgentRunner 域无关结构门禁。

## 已清记录（2026-12-23 收尾）

- **MCP 审批语义**：`Ability.autoAllowHeavy` 只给 `MCP_APPROVAL=allow` 的 owner 显式 opt-in，HEAVY 默认仍 ASK；>100 工具阶段的 `mcp_call_tool` 改为 HEAVY，内层调用经 `ToolRuntime.dispatchNested` 走真实工具 preflight/同一 guard/审计，显式 HITL 批准可覆盖默认 HEAVY ASK，但 per-tool DENY 仍阻断；补 4 条回归（allow、AUTO 不可绕过、HITL approved、per-tool deny）。
- **后台 Executor 生命周期**：新增容器拥有的 `BackgroundExecutor`（AppModule stop hook），`RunDiagnosisAbility` / `SubagentTaskManager` 构造注入共享执行器，移除每次调用 `newVirtualThreadPerTaskExecutor` 与无托管字段；FlowDriverWiringTest 新增 stop 断言。
- **Web 知识层/DTO 清理**：删除 `DocumentKnowledgeIndex.search` 与 `documents_fts` 维护（检索唯一真源 = `DocumentChunkStore` 的 knowledge_chunks_fts）；`WebToolsService.tools()` 直接返回 `ToolDef`，删 `LlmTool` DTO 与 `fromLegacy` 桥；docs/rag、STORAGE、配置说明同步。



## 已清记录（2026-12-19）

- **B6 回测/缓存 P2**（`37eed4e3`）：成交模型补齐成交量/参与率上限与部分成交、主板 ST ±5%（20%/30% 板块保持）、历史印花税、`intendedCash`、极小持仓负净额保护；宇宙 coverage 在标定/调度/多策略结果显式输出，`scoringDates` 与 `panelTasks` 拆分；news/fundflow/sector 内容指纹，`loadScoreCache` 整文件严格校验并保留诊断字段，删除不校验 universe 的 `FactorPanelStore` 2 参 API；`BatchResult` PIT 严格抛错、`AiguSignalStudy` 保留 forward 尾部、行业历史与附件相关时区统一 Asia/Shanghai。新股无涨跌幅豁免因缺少可靠上市日数据源保守关闭。
- **D1 测试并行**（`49ca8b16`）：9 个模块显式 `junit-platform.properties` 关闭并行（`same_thread`）；清理全仓 `@ResourceLock` 与相关 import。
- **D2 环境变量沙箱**（`49ca8b16`）：新增 `scripts/test-clean-env.sh`（临时 HOME/XDG/TMPDIR、`env -i` 清 `HARNESS_*`/`FREEWAY_*`/`JENO_*`、保留工具链与全部 `GITHUB_*`、EXIT trap 清理、退出码透传），CI backend 改用该脚本。
- **D13 认证边界**（`49ca8b16`）：新增全局 `ApiAuthFilter` 覆盖全部 `/api/**`（loopback 信任本机 OS 用户；非 loopback 必须 `HARNESS_ADMIN_TOKEN` Bearer，env/`-D`/`config.json`）；非 loopback 无 token 启动 fail-fast 并关闭容器；明确单用户本地平台不引入多租户/注册登录。
- **附件 TOCTOU**（`49ca8b16`）：`ChatAttachments.load` 记录 `fileKey/size`；`extractText/imageDataUrl` 使用 NOFOLLOW 单次原子打开 channel + fileKey 校验 + 20MB 流式上限，拒绝 symlink/路径替换/超限；Javadoc 与 `docs/file-secret-boundary.md` 明确缩小窗口、不承诺抵抗同用户原地改写。

安全边界（单用户本地模型、网络暴露、文件/附件读取）见 `docs/account-boundary.md` 与 `docs/file-secret-boundary.md`。
