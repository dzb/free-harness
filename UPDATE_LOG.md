# 更新日志

## v0.2.0 (2026-11-05)

### 破坏性
- **picocli CLI 整体移除**（`fa` 命令不再存在）— Web 是唯一交互面；脚本化场景走 HTTP API
- **自选/持仓落 SQLite** — 旧 `store/watchlist/cn.json` 与 `portfolio.json` 首次启动自动迁移进
  `freeway.db`（default 账户），原文件改名 `*.bak-migrated` 归档；`WatchlistStore` 删除

### 多账户
- 账户 = 自选 + 持仓 + 成交流水的归属单位，绑定 investStyle（诊断风格随账户）
- 新 API：`GET/POST /api/accounts`、`GET/PUT/DELETE /api/accounts/{id}`、
  `GET/POST/DELETE /api/accounts/{id}/watchlist`；旧接口加 `?account=` 参数（缺省 default）
- **universe / account_watchlist 语义拆分**：全市场同步（bootstrap）写入采集域 universe，
  不再污染用户自选页；采集/评分/新鲜度吃 universe，诊断面吃账户自选
- Scheduler `auto_diag` 逐账户 × 各自风格 × 各自自选
- 持仓成交落库原子化（trade+holdings+cash 单事务，SQLite）

### 统一工具抽象 + 权限引擎 + HITL（借鉴 solon-ai FunctionTool/harness）
- `ToolDef`：builder 式统一工具抽象（name/description/JSON Schema builder/readOnly 标记/
  执行闭包），含手写 Map schema 的桥接迁移；工具名强制小写规范
- `PermissionEngine`：规则引擎（priority DESC、同优先级 DENY>ASK>ALLOW 收敛、
  内置段 priority≥100 压用户段、参数匹配器可写类别输出）
- `HitlBatchGate`：批量门禁（预决策覆盖引擎、整批挂起零执行、恢复复用原 call id
  防 callId 漂移决策失配——solon-ai 踩坑语义）
- 单测 21 项（规则收敛/内置压用户/类别输出/批量挂起/call id 复用/预决策覆盖/
  schema 生成/非法名拒绝/legacy 迁移）

### ToolLoopGuard 死循环守卫（借鉴 cindy loop-guard 四层设计）
- 四层判定：连续一字不差(4) → 滑窗指纹 ping-pong(12窗 distinct≤2) → 轮转(16窗 distinct≤4) → 契约错误风暴(同工具同类错误 3 次)
- 节奏排除（结果间隔 ≥30s = 等外部进度，豁免 1-3 层）+ 最终上限（连续 30 次/持续 60 分钟不经复核直接停）
- 纯读侦查白名单（无写入 + 128 次只读 + distinct≤32 + 指纹重复≥4 → 豁免第 2 层）
- 契约错误长度门（>600 字符不参与分类，防"连续编辑含同款错误文案的文件"误判）
- 增量 onResult API（不做 IO、不发复核），供 cortex 循环/诊断管线接入

### Web Search / Fetch（借鉴 Tianshu 链式设计 + DeepSeek API）
- `web_search`：后端链（DeepSeek 官方 search API 首选 → DDG 抓取零配置兜底），凭据缺失/端点不可用静默跳过
- 跑题守卫：HTTP 200 但结果与查询零相关 → 落穿继续走链；全落穿时降级标注返回（低置信兜底）
- `web_fetch`：DeepSeek Fetch 服务端抓取 → 本地直连兜底（SSRF 黑名单含 IPv4 过渡前缀镜像）
- DeepSeek 响应的 rerank_score/authority 直接进结果行（[优质]/[极权威] 标注供 PM 加权）
- 配置：`WEB_TOOLS_ENABLED`（总开关）、`WEB_SEARCH_BACKENDS`、`SEARCH_API_BASE`、`SEARCH_API_KEY`

### MCP 外部工具接入（借鉴 solon-ai McpClientProvider）
- 官方 Java SDK `io.modelcontextprotocol.sdk:mcp-core` 0.14.1 + `mcp-json-jackson2`（**必需**：
  mcp-core 只有接口，JSON 实现走 SPI，缺了运行时报 "No default McpJsonMapper implementation found"）
- 三传输：stdio 子进程 / SSE / Streamable HTTP；类型别名归一（stdio|local、sse、streamable|http|remote）
- **schema 透传**：MCP inputSchema 不二次建模，从 `JsonSchema` record 重构回 JSON 字符串进工具面；
  执行器就是 `args -> callTool(name, args)` 闭包
- **懒连接**：首次工具发现才 `initialize()`；未配 server = 零开销
- **自愈**：传输错误 → close → 重连 → 重放；连接失败指数退避（1s×2^n，上限 60s）
- `McpToolsService` 门面：三种配置形态（裸数组 / `{"servers":[...]}` / Claude Desktop
  `{"mcpServers":{...}}`）、后台虚拟线程预热（`tools()` 最多等 2s）、同名先注册者胜、
  工具数上限 `MCP_MAX_TOOLS`（默认 24）、热重载、工具名规范化（`mcp_<server>_<tool>`，
  调用仍用 wire 名）
- 新 API：`GET /api/tools`（agent 实见工具面）、`GET /api/tools/mcp/status`（连接状态）、
  `POST /api/tools/mcp/reload`（热重载）
- 优雅关闭：MCP stdio 子进程在 shutdown hook 中先杀，否则 JVM 退出挂住
- 单测 24 项（配置三形态/名称规范化/上限/坏配置降级 + 真实 stdio 子进程实跑全链）；
  端到端验证：应用启动后 `/api/tools` 返回 web + MCP 工具，3 次热重载无子进程泄漏，退出后子进程归零

### 发布包首次启动自举（全新部署可用）
- **建表/迁移全自动**：SQLite 表由各 store 的 `ensureTables` 建，`_migrations` 由框架 migration runner 跑
- **修 universe 永不填充**：`universe`（采集域）唯一填充路径读 `stocks-cn.txt`，而该文件
  仓库里零 writer — 全新部署恒空表，老部署只有历史 JSON 迁移残留的个位数
  （实测生产库 13 只）。后果：盘前基本面刷新 / 事件因子同步 / 手动全量补采 / 屏幕快照
  全部跑 0 只。改为启动时按 90% 覆盖率从 `StockInfoIndex` 补齐（只增不删，可用
  `-Dfreeway.data.universe.autoseed=false` 关闭）
- **首次自举**：`fin_data` < 1000 行时后台回填 fundamentals/news/fundflow/announcements，
  与 K 线采集并行（东财 vs 腾讯/百度，不同限流器）。没有它全新部署批量评分恒为 0 只
- 端到端实测：全新 `user.home` 启动 → universe 2500~5577 只、fin_data 0→63287 行、
  factor_daily 0→36512 行、批量评分 0 只→12 只（K 线尚在填充，流动性门槛逐步放开）

### 概念模型落地：Harness / Ability / Tool / Agent 一等公民化（2026-11-05）
- **Tool 统一**：`LlmClient.chatWithTools` 改收 `List<ToolDef>`，删 `LlmClient.Tool` record 与
  `WebToolsService.LlmTool` 影子 record —— 三种工具形状归一为 ToolDef 一种
- **Ability SPI**（`data/ability/`）：`Ability`（id/title/**whenToUse**/tools(Bindings)）+
  `AbilityRegistry` 能力池（仿 StrategyPluginRegistry contribute 模式，重复 id 启动即抛，
  resolve 同名先注册者胜）+ `AgentSpec`（**Agent = 选择结果**：abilityIds + deniedTools）
- **三个首批 Ability**：`MarketDataAbility`（search_news/get_fund_flow/deepen_data 从
  ResearchManager 迁出，依赖全在 data；无 code 绑定时隐藏资金流工具）、
  `WebResearchAbility`、`McpExternalAbility`
- **ToolRuntime 守卫调度**（`data/tools/`）：三种 dispatch 风格归一 —— 按名找 ToolDef →
  PermissionEngine 裁决（DENY 拒绝文本 / ASK 待审批不执行 / 空规则=ALLOW 行为保持）→
  执行 → ToolLoopGuard（SUSPECTED 注入警告让 LLM 自纠，HARD 抛 AbortedException 终止
  整轮并闩住，`resetRun()` 按 run 重置）。**PermissionEngine/HitlBatchGate/ToolLoopGuard
  三件建了很久的守卫首次接入运行时**
- **ResearchManager 成为第一个显式 Agent**：删手写 CORE_TOOLS/mergeTools/extraToolDocs，
  工具面 = `registry.resolve(research-manager spec, Bindings{code,market,session})`，
  prompt 工具文档从解析出的实际工具面生成（不再硬编码）
- `GET /api/tools` 改按 ability 分组（abilityId/title/whenToUse/tools[]）
- ToolLoopGuard 从 data.web 迁到 data.tools（守卫是 harness 职责）
- 实测：启动冒烟 `/api/tools` 三组 ability 正确分组（market-data 无 code 绑定时正确隐藏
  get_fund_flow/deepen_data，mcp 未配置空面）；light 诊断全链走通（用户 key 已失效返回 401，
  但装配→解析→prompt→发送全链验证，manager 失败路径按设计不落缓存）
- 单测 +31（AbilityRegistry 8 / ToolRuntime 8 / guard 迁包 15）；data 253 / analyst 37 / app 95 全绿
- 对照评估（cindy/soloncode/tianshu 有哪些 harness/ability/tool 值得吸收）：`docs/agent-upgrade-assessment.md` 五·补4

### Chat 接入工具循环 + 能力抽取增强（2026-11-06）
- **Chat = 第二个显式 Agent**：`chat` AgentSpec（market-data + web-research + mcp-external），
  general chat 从 TODO 桩升级为 LLM 工具循环（fast 客户端，maxTurns=3）；消息含 6 位代码时
  注入 code 绑定（个股工具进面）；用过 web 工具时回复追加"🔍 已联网核验"标注
- **对话全路径进 general chat**：needsClarification 与未识别意图不再回固定文案，
  一律走 LLM+工具兜底（LLM 比固定文案更会澄清）
- **审批策略单一真源**（cindy approval-policy）：`Ability.autoAllow(toolName, readOnly)`
  ——工具是否免审由声明它的 Ability 决定，缺省只读放行/写副作用待审批（fail-closed）；
  ToolRuntime 不再自造规则；PermissionEngine 降为用户显式规则层（DENY/ASK 压过一切）
- **工具执行预算**（Tianshu tool-pipeline 简化）：`ToolDef.timeoutMs`（缺省 60s），
  超时返回错误文本，慢源不再拖住整轮循环
- **MCP 网关四阶段降级**（solon-ai McpGatewayTalent）：≤24 平铺完整 schema /
  25-100 桩 schema + `mcp_tool_detail` 取回 / >100 只暴露 `mcp_search_tools` +
  `mcp_call_tool` 两代理——替代原 MCP_MAX_TOOLS=24 静默截断（现改为 200 安全天花板）
- **AI 自举 MCP 配置**（soloncode ManagerTalent）：`POST /api/tools/mcp/servers` 运行时
  新增/同名覆盖 server 并持久化 mcp.json + 热重载；`DELETE .../servers/{name}` 移除；
  MCP_SERVERS 内联模式拒绝写
- **strict schema**（solon-ai）：builder 生成的工具 schema 加 `additionalProperties:false`
  （MCP 透传 schema 不动）
- **守卫按线程隔离**：ToolRuntime 守卫/abort 闸从进程单例改 ThreadLocal——并发诊断 run
  与 chat 的循环状态互不污染（旧实现跨 run 串状态）
- 端到端实测：MCP 自举 round-trip（POST→连接 fixture server→/api/tools 可见
  mcp_fixture_echo→DELETE→消失）；chat 全路径到达 LLM（用户 key 失效 401，
  装配→解析→循环→错误处理验证到位，key 恢复即通）
- 单测：data 264（+27：超时/审批/降级/持久化/线程隔离）/ analyst 37 / app 95 全绿

### 能力全面 tools 化 + chat 工具循环实战加固（2026-11-06）
- **新增三组 Ability**（回答"原有能力是否 tools 化"——此前仅 5 个静态工具）：
  - `quotes`：search_stock（名称→代码）/ get_quote（实时报价+PE/PB）/ get_indicator
    （ma/macd/rsi/kdj/boll）/ get_sector_hot（热门板块）。K 线原始明细与全市场筛选
    故意不露（粒度与成本）
  - `portfolio`：get_portfolio / list_watchlist / watchlist_add / watchlist_remove /
    list_alerts / alert_add / alert_remove。审批：读放行；自选与预警写显式放行
    （用户本人会话低风险写）；**record_trade 故意不做成工具**——真金白银不进对话
  - `diagnosis-history`（驻 analyst）：get_latest_diagnosis 读当日缓存，不重跑
- **chat AgentSpec 扩容**至六组 ability；意图分类器重排——行情/自选/搜索意图先于
  诊股（"茅台多少钱"不再被带进诊断流），指标关键词（均线/macd/金叉…）入行情意图；
  四个"即将推出"桩 handler 删除，全部由 LLM 工具循环取代
- **MiMo 实战暴露并修复三个兼容性问题**（用户切到 api.xiaomimimo.com / mimo-v2.6-flash）：
  1. ToolDef 参数类型白名单校验——参数描述误传类型位时启动即抛（此前会在网关侧
     400 "Invalid request parameters"）
  2. 网关把上游原始响应体嵌进 content（实测回 gpt-* 响应 JSON）→ 识别 choices
     形态按纯文本处理；回答包进任意 JSON（thoughts/error…）→ 取最长字符串值兜底
  3. 部分模型把 tool_calls 以 JSON 文本吐在 content → 服务端识别并转换为真实调用
     （限长 2000 防误伤）
- **端到端实测（真实 MiMo）**："把茅台加自选"→ search_stock→watchlist_add→SQLite 落库 ✓；
  "均线情况"→ 三工具文本调用全执行 ✓；报价数据空缺被 LLM 如实告知（全新库未采集，
  非工具缺陷）
- 单测：data 270 / analyst 37 / app 95 全绿

### 回测框架：测试修复 + Job 化 + 标定服务 + agent 面（2026-11-06）
- **ValueV2Test 4 失败修复**：`0551a9dc` 重做建仓模型（垒砖制）未更新测试——4 个失败断言
  的是旧状态机语义。重写为钉住垒砖模型：上砖价再跌 6% 补砖（净值 3%，"第N/8砖"）、
  WAIT/PROBE 不再压 2/3 只上限与折价（首仓=3% 一砖，状态机只决定总仓上限）、
  旧"右侧aigu加仓"在砖模型下不再触发（逆击走砖路径 ×2）。strategy/backtest 回归网
  自 11-01 以来首次全绿（55/15）
- **回测 Job 化**：`BacktestJobService` — `POST /api/backtest/jobs`（202+jobId，虚拟线程）
  → `GET /api/backtest/jobs/{id}`（status/result）→ `DELETE`（仅 queued 可取消——
  running 引擎无中断点，取消标记徒增歧义，如实 409）。同步端点 `/api/backtest/run`
  保留（前端兼容）但改为调用同一执行构造（策略构造从 handler 收敛到 service）
- **⚠ 发现并修复装配断裂**：`@SubModule` 子模块（BuiltinStrategyModule）的
  `b.contribute(StrategyPlugin.class)` 在 freeway 1.5.7 下**不排空**——
  StrategyPluginRegistry 注入空表，回测提交即 "Unknown strategy plugin"。
  此问题静默存在（10-30 升级后无人跑过回测）。修复：AnalysisModule 显式委托
  `new BuiltinStrategyModule().bind(b)`；BacktestJobService 构造时日志打印注册表
  内容（空表第一时间暴露）
- **权重网格标定**（还 CLI 删除的债，旧 `fa cal` 无服务端实现）：
  `WeightCalibrationService` — 旋钮→取值网格（≤200 格），逐格临时设 sysprop →
  插件全新构造策略 → 完整回测 → 收集指标矩阵 → 恢复属性；全程持 BacktestGuard
  独占租约；矩阵落盘 + 内存/磁盘双读查询。QFQ 口径教训写进类注释
- **backtest Ability**：submit_backtest / get_backtest_job / list_backtest_jobs /
  submit_calibration 四工具，autoAllow 放行（计算 job 无持仓副作用）；
  chat AgentSpec 扩至七组 ability
- 端到端实测：插件注册 [garp,value,momentum,aigu] → job 提交 → completed →
  指标可查（新鲜库无数据收益 0 属正常）；/api/tools backtest 组四工具在面
- 单测：data 270 / strategy 55 / backtest 15 / analyst 37 / app 95 —— **五模块首次全绿**

### 数据库：backtest_runs 表 + freeway.db 改名 harness.db + 存储层借鉴（2026-11-06）
- **backtest_runs 表**（`BacktestRunStore`，data.db 模块）：回测 job 历史进 harness.db——
  状态每次变更 upsert（queued/running/completed/failed/cancelled），completed 行带指标列
  （total_return/max_drawdown/sharpe/win_rate/trades，TEXT 存防 REAL 漂移）与结果文件指针
  （大 JSON 不进库，真源仍是 outputs/backtest/）。收益：**job 凭据跨重启有效**（内存淘汰后
  从库回落）、`list_backtest_jobs` 内存+库合并去重、按策略过滤为实验闭环 diff 打地基。
  单测 5 项（upsert 幂等/跨重启重开/新→旧排序/策略过滤/空 id）
- **freeway.db → harness.db**：启动自动整组改名迁移（含 -wal/-shm sidecar；改名非复制——
  避免双库并存旧数据被误读）；SchedulerModule 备份路径带旧名回退；8 个直写库运维脚本
  指向新名+旧名回退；文档同步。真库演练验证：迁移日志 → 表数据完好 → job 跨重启可查
- **存储层借鉴探查**（cindy/soloncode 实读，落 assessment 五·补5）：
  cindy = SQLite 纪律模板（迁移前物理备份+失败文件回滚+先清旧备份的磁盘满死锁教训、
  FTS5 派生索引+CJK MATCH/LIKE 双路、瘦身时 cleared_at 标记、pragma 集中一处）；
  soloncode = 写入纪律（tmp+ATOMIC_MOVE、空快照不落盘、陈旧缓存复活教训、
  失败语义不对称成文）。明确不抄：逐账号分库（个人平台 account_id 列足够）、纯文件路线

### 按账号分库（cindy 模式，2026-11-06）
- **数据域切分**（非整库切）：系统库 harness.db 留 universe/kline_*/factor_daily/fin_data/
  corporate_events/data_coverage/backtest_runs + **accounts 注册表**；账号库
  `accounts/{id}.db` 留 account_watchlist / portfolio_holdings / portfolio_trades /
  account_state（cash）——**无 account_id 列，文件即隔离，串库结构上不可能**
- `AccountDbManager`：懒打开+进程内缓存+关闭钩子统一收连接（EBUSY 教训：未关句柄
  卡文件删除）；id 安全校验拒路径穿越（现有 id 含中文合法，仅拒 `/ \ ..` 与超长）
- **cash 迁入账号库**：随成交变动、必须与持仓同库才保 recordTradeTx 原子事务；
  主库 accounts 表 DROP cash 列
- **一次性迁移**（cindy 纪律）：VACUUM INTO 物理备份先行（harness.db.bak-account-split）
  → 逐账号 写入→行数校验→删主库行（校验失败主库行保留可重试）；幂等（文件存在跳过）
- **AccountStore 公开 API 一个字不变**——13 个消费方零改动，内部换路由；
  deleteAccount 增加删除账号库文件；recordTradeTx 原子性由同文件事务保证
- 真库演练（1.9GB 生产库副本）：改名迁移 → 分库迁移（default 13 自选 /
  动量小仓 2 自选+1 持仓+1 成交+现金 200000）→ /api/accounts 现金正确读出 ✓
- 单测：AccountSplitTest 5 项（物理隔离/现金原子/主库行迁移/删户删文件/穿越拒绝）
  + AccountStoreTest 7 项全绿；全量 data 280 / strategy 55 / backtest 15 / analyst 37 / app 95

### 诊股 agent 化路线 B 阶段 1+2（2026-11-06）：分析师入能力池 + manager 定向追问

骨架保留（DAG/SSE/预算/失败语义/键契约全部不动），关节 agent 化：

- **阶段 1 — 分析型 Ability SPI**（`data.ability.AnalysisAbility`，与工具型并列）：
  id/title/**whenToUse**（何时深挖此维度的边界声明）/analyze(追问, 原报告, 绑定)。
  `AnalysisAbilityRegistry` 同构纪律（去重/fail-fast/宽松查找——兼容裸角色名与中文标题）。
  7 个角色分析师经 `AnalystAnalysisAdapter` 入池（技术面/基本面/情绪/新闻/政策/解禁/游资）
- **阶段 2 — ask_analyst 定向追问**（`ResearchOrchestrationAbility`，manager 的门面工具）：
  发现矛盾/缺口时带具体问题重新唤起对应分析师——**原报告随行**（不做全量重算，
  追问的价值在指向性）；每次诊断限 3 次（tools(Bindings) 每轮新建闭包计数器）；
  SSE 发 `ask_<role>` 合成节点事件（前端通用 node/status 消费，零改动）；
  readOnly → 自动放行，循环守卫照记（重复相同追问会被 SUSPECTED 拦）
- ResearchManager：SPEC 加 orchestration；运行绑定补 reports/listener/styleCtx/marketLabel；
  prompt 增 STEP 3.5（追问要指向性，禁止"再分析一遍"）
- **顺带修两个真缺陷**：① `Ability.Bindings.of` 用 Map.copyOf（拒 null）——同步诊断路径
  listener=null 时生产 NPE，改为过滤 null 项；② `AnalysisAbilityRegistry` 漏绑 DataModule
  ——RuntimeHookOrderingTest 容器启动即抓（该测试的存在价值实证）
- **真实 MiMo 端到端**（600519 light 诊股）：manager 自主发满 3 次追问——
  ask_fundamentals（估值三模型重估）、ask_policy（消费税落地概率 35%+可查信号清单）、
  ask_lockup（解禁核验+结构性确认）；**追问成果全部流入最终综合**（三模型中枢 1550/
  期望损失折价 3-4pp/零解禁置信 75-80%）。SSE 合成事件正常，前端零改动
- 单测：AnalysisAbilityRegistryTest 3 + ResearchOrchestrationAbilityTest 6；
  全量 data 283 / strategy 55 / backtest 15 / analyst 43 / app 95 全绿

### 诊股 agent 化路线 B 阶段 3：失效条件 → 验证账本 + 自动预警（2026-11-06）

- **`InvalidationTracker`**（data.db，harness.db 表 invalidation_tickets）：
  把 PM 决策的失效条件从报告里的一行字变成可追踪账本。自动拆两类：
  **价格型**（中文价格动词 跌破/低于/失守/站上/站稳/突破/升破/高于 + 数字）
  → 自动建 AlertService 预警（到价即可观测，无需盯盘）；**语义型**（"批价跌破前低"/
  "连续两季营收降超5%"）→ 存待复核项。每单带 30 日复核到期日
- **`DiagnosisCloser`**：诊断收尾自动建单（fail-soft——闭环失败不影响已完成诊断）；
  分析模块绑定（InvalidationTracker + AlertService 注入）
- **`invalidation` Ability**（chat 工具面八组）：list_invalidations（待复核/某股全部）+
  settle_invalidation（结案：invalidated 应验=判断错 / held 窗口内未应验=判断得到支持 /
  closed 作废；pending→终态单向，二次结案拒绝）；
  `GET /api/invalidations?code=`  HTTP 查询
- **实测发现并修复多阈值误取**：600519 的失效条件含 4 条语义 + 2 条价格（1160 离场线、
  1800 批价线），首版解析取到先匹配的 1800——丢了更关键的 1160 硬防线。改法：
  多个下行阈值取最高（最先触发的离场线），below 优先于 above（失效单盯离场不盯上行）
- **真实 MiMo 两单端到端**：600519（修复后单据正确）、600036（NIM/不良率语义型 +
  41 元 BVPS 离场线 → 预警 below 41）；诊断闭环 fail-soft、SSE/缓存零影响
- 单测：InvalidationTrackerTest 13 项（解析 5 形态/百分比不误判/多阈值取离场线/
  建单/空条件不入账/状态机/查询）；全量 data 294 / strategy 55 / backtest 15 /
  analyst 43 / app 95 全绿

### 诊断历史 FTS5 全文搜索（cindy 派生索引模式，2026-11-06）

- **`DiagnosisSearchIndex`**（analyst/store，FTS5 表于 harness.db）：JSONL 文件为真源、
  索引是可重建的派生物——count 校验（meta 行数 ≠ 文件行数 → TRUNCATE 全量重建），
  写穿透（DiagnosisStoreV2.save → index()，**索引失败只告警不阻塞主路径**）
- **CJK 双路搜索**（cindy fts.ts 教训直抄）：unicode61 把连续中文当一个 token，
  MATCH 搜不到子串——MATCH（短语转义防注入）与 LIKE 兜底并行，(code,date) 去重，
  MATCH 命中优先排序；FTS 语法注入降级 LIKE；LIKE 不设 LIMIT 防截断 bug
- `GET /api/diagnosis/search?q=&limit=`；新增 `DiagnosisStoreV2(baseDir, searchIndex)`
  构造（旧单参构造保留给测试）；analyst pom 补 sqlite-jdbc test 依赖
- 真库演练：99 行历史首搜触发全量重建（136ms），中文子串"批价"/"解禁"命中正确，
  二搜 17ms
- 单测 6 项（CJK LIKE 兜底/ASCII MATCH/count 校验重建/文件真源自愈/空查询/
  FTS 语法注入不炸）；全量 data 296 / strategy 55 / backtest 15 / analyst 49 / app 95

### HITL 接线：chat 工具循环挂起/恢复（2026-11-07）

`MCP_APPROVAL=ask` 与用户 ASK 规则从此真正可用——工具调用待审批时**对话挂起**
而非空转，批准后**复用原 tool_call id** 从挂起点续跑（防决策失配，assessment
防御细节 #1 落地）：

- **ToolRuntime**：`dispatch(face, name, args, suspendOnAsk, preDecision)` —
  ASK 且调用方声明可挂起 → 抛 `PendingApprovalException`（携带工具/参数/理由）；
  诊断循环等无恢复能力调用方维持"待审批文本"语义不变。`preDecision`
  （ALLOW/DENY）压过 owner 与用户规则——DENY 即便只读也拦
- **LlmClient**：`ChatSuspendedException` 携带恢复所需全部状态（到挂起点为止的
  完整对话，最后一条 = 含 tool_calls 的 assistant 消息）+ `chatWithToolsResume`
  （从既有消息续跑，不重播已完成轮次）；runToolLoop 抽取共用；
  `sendAttempt`/`Message` 放宽到 protected/包私有（脚本化测试）
- **ChatAgent**：挂起 → `ChatHitlStore`（内存态，TTL 1h，同会话单在途单）存
  恢复态 → 返回 `ApprovalResponse`（审批卡片：toolCallId/工具/参数）；
  恢复：批准 → 预决策 ALLOW 执行原调用 → 追加 tool 消息 → 续跑 → 最终回复
  直接作为批准请求的 HTTP 响应返回；拒绝 → tool 结果 = 拒绝文本，LLM 据此作答
- `POST /api/chat/hitl/respond {toolCallId, decision}`；`ApprovalResponse`
  序列化进 chat 响应协议（type=APPROVAL_REQUEST，前端可渲染审批卡片）
- 顺带修：ToolRuntime preDeny 分支挂错位置（owner 放行后永不达）
- **真实端到端**（MiMo + MCP_APPROVAL=ask + stdio fixture server）：
  echo 请求 → 挂起返回审批卡 → 批准 → `echo:你好世界` 执行 + 续跑回答 ✓；
  再触发 → 拒绝 → LLM 如实转述"用户拒绝执行" ✓
- 单测：ToolRuntimeTest +4（挂起异常/文本语义保持/预决策 ALLOW 压 owner/
  preDeny 拦只读）、ToolLoopSuspendResumeTest 3 项（挂起携带状态且不再发
  上游请求/恢复复用原 call id/拒绝路径）；全量 data 300 / strategy 55 /
  backtest 15 / analyst 52 / app 95 全绿

### TUI 终端客户端 + 意图分类器三处真 bug 修复（2026-11-07）

前端 agent 化判定为大改（审批卡/追问流/账本视图与旧页面型假设不兼容）——
先做 TUI 跑通整体流程，Web 重构押后：

- **`TuiMain`**（app 模块 `tui/`，rides uber-jar，零新增依赖）：
  `java -cp free-harness.jar com.jujin.harness.tui.TuiMain [--url URL]`（缺省经
  runtime/http.port 发现本地后端）。纯 HTTP 客户端零业务逻辑：
  直接输入=对话（工具循环；待审批时终端内 y/n，恢复后继续）；`/diag` SSE 流式
  诊股（含 ask_* 追问事件）；`/inv` 验证账本；`/bt` 回测 job 提交+轮询；
  `/search` 诊断历史 FTS；`/alerts` / `/tools`
- **TUI 冒烟暴露意图分类器三处真 bug（全修）**：
  1. `TickerNormalizer.normalizeCn` 只查长度——"诊断一下茅台"（恰好 6 个汉字）
     被当成股票代码放行。改 `s.matches("[0-9]{6}")`（与 AGENTS.md "非 6 位一律
     空串"的文档语义对齐）
  2. `isProfileGuidanceIntent.matches("\\d+")` 劫持裸 6 位代码（设计给画像问答
     的数字回答）——排除 6 位
  3. `TickerResolver` 名称命中即强推诊断流——"用 mcp 工具 echo TUI测试"被劫持
     （TUI 是真实股票简称）。改为：名称命中但无诊股动词 → chat（工具循环自主
     处理）；裸 6 位代码/明确诊股动词才走诊断流
- `IntentClassifierTest` 6 项钉住路由语义（裸代码/诊股动词/名称命中/chat 不被
  劫持/行情词优先/自选词优先）+ TickerNormalizer 回归 2 断言
- 端到端（真实 MiMo）：TUI 内 mcp 工具请求 → 审批卡 → y 批准 → 恢复执行 ✓；
  "600519 现在多少钱" → get_quote 真实报价 ✓

### 数据层再规划：HARNESS_DATA_DIR + 拆库 + ChatMemory 落盘（2026-11-07）

agent 视角的数据层再规划（路由原则/Ability×数据矩阵见 assessment 五·补6）：

- **`DataLayout`**（data 模块）：数据布局单一真源——散落 user.home 拼接全收口
  （AgentConfigLoader/ConfigBootstrap/McpToolsService/DataReadinessChecker/
  SchedulerModule/TuiMain/DataModule 等）。**`HARNESS_DATA_DIR`** 环境变量可
  重定向数据根（便携部署/容器/多实例）
- **harness.db 拆库**（所有权重构：公共可再生 vs 用户不可再生）：
  `shared/market.db`（kline_*/factor_daily/fin_data/corporate_events/universe/
  data_coverage/_migrations）+ `users/registry.db`（accounts/验证账本/回测 runs/
  诊断 FTS/遗留账号域表）。`DatabaseSplitMigration` 通用 ATTACH 迁移器：
  DDL+索引复制→INSERT SELECT→行数校验→旧库留档 .pre-split.bak；
  主库（freeway.db.url）指向 market.db，`UserDatabases` 管理器提供 registry.db
- **迁移器实测抓出两 bug**：① DDL 表名残留（"CREATE TABLE mkt.kline_daily
  kline_daily"——qualify 只替换前缀未消费原名）；② 同一 Statement 迭代
  ResultSet 边 execute 关游标（"stmt pointer is closed"——索引复制改先收集
  后执行）。真库 1.9GB 演练：14 表全迁、行数校验全过、账户/行情/验证单 API 全通
- **ChatMemory 落盘**：原为纯内存重启丢对话（实测发现）。tmp+ATOMIC_MOVE
  原子写（soloncode 纪律）+ userId→sessionId 索引（重启续聊）+ 滚动窗口保持；
  `chat.memory.persist` 开关
- 单测：AccountSplit/AccountStore/BacktestRunStore/InvalidationTracker/Diagnosis
  SearchIndex/ChatMemory 全适配全绿；全量 data 300 / strategy 55 / backtest 15 /
  analyst 52 / app 105

### 阶段 C：documents 知识层 + DataSession 解锁（2026-11-07）

web 结果不再纯透传——fetch 全文沉淀为可检索资产：

- **`DocumentKnowledgeIndex`**（data/web，documents 表在 market.db 公共库）：
  web_fetch 成功后自动落库（fail-soft 不影响 fetch 本身）；url SHA-256 去重
  （同 url = 刷新内容与时间）；FTS5 + CJK MATCH/LIKE 双路检索（DiagnosisSearchIndex
  同款纪律）；**⏳超龄标注**（>30 天的检索结果前缀"旧（N 天前抓取）"——金融信息
  保质期短，防 agent 把过期内容当现状）
- **`search_documents` 工具**入 web-research ability——"之前抓的那个页面"类问题
  必用；web-research whenToUse 更新
- **DataSession 进 chat 绑定**：有 code 时 LocalDataStore.newSession →
  deepen_data（按需补数）在对话里解锁（此前 DataSession 是诊断私有物）
- **实测修复 WebResearchAbility 丢 schema 真 bug**：LlmTool→ToolDef 转换时
  fromLegacy 未调用——web_fetch/web_search 的参数 schema 全空，模型不知 url
  参数（"url 参数缺失"）。修复后 fetch→落库→检索全链通
- 端到端：chat fetch baidu.com → 全文落 market.db documents 表 →
  search_documents 命中"百度首页导航内容" ✓
- 单测：DocumentKnowledgeIndexTest 6 项（CJK/url 去重刷新/⏳标注/空内容忽略/
  FTS 注入降级/真源语义）；全量 data 306 / strategy 55 / backtest 15 /
  analyst 52 / app 105 全绿

### 缺省用户统一为 local（2026-11-07，同日回退保持 default）

- 曾改为 local 后回退：用户拍板保持 `default`——`AccountStore.DEFAULT_ID`
  与 chat/TUI 缺省 userId 均为 `default`
- 反改名迁移：`accounts/local.db` → `default.db`（AccountDbManager 构造时）、
  registry.db 里 accounts 表 local 行 → default（仅当 default 不存在时）
### 阶段 D：data-pack 导出/导入 + free.sh + check_data（2026-11-07）

- **data-pack 导出/导入**（`DataPackService`）：`POST /api/admin/export-datapack`
  打包 market.db（VACUUM INTO 产出自包含副本——WAL 数据并入，不打包 wal/shm
  sidecar）+ cache/ JSONL；`POST /api/admin/import-datapack` 自动备份现有
  market.db → 解包覆盖 → **删旧 -wal/-shm sidecar**（旧 WAL 覆盖新 db →
  malformed 实测抓出并修复）→ ZIP Slip 路径穿越防护。用途：新装零等待——
  导入 data-pack 后 K线/因子/财务/目录立即就绪，不用等数小时 bootstrap
- **`check_data` 工具**入 quotes ability：查本地覆盖（K线深度/最新日/因子），
  get_quote/get_indicator 报"无数据"时先确认，缺失可建议用户触发采集
- **`bin/free.sh`** 进发行包（assembly `release/bin/*` 自动带上）——
  TUI 快捷启动（自动发现端口）；setup.sh 帮助加 TUI 行
- 端到端：导出→删库→导入→`integrity: ok` + kline/universe 全量恢复 +
  accounts 可读 ✓
- 单测：BuiltinAbilitiesTest 更新（check_data 面 + null 防御）；
  全量 data 306 / strategy 55 / backtest 15 / analyst 52 / app 105 全绿

### 路线 B 阶段 4：agent 自由模式 + token 预算 + TaskContract（2026-11-07）

DAG 仍是默认（light/full）；`DIAGNOSIS_MODE=agent` opt-in 自由循环：

- **token 预算闸**：`LlmClientDefault.setTokenBudget()` + `creditRunTokens` 超限抛
  `TokenBudgetExceededException`（终止当前 run，上层按"失败即弃不落缓存"处理）。
  `DIAGNOSIS_TOKEN_BUDGET` 配置（0=不限）。agent 模式必设——自由循环 token 方差
  是固定 DAG 的 3-20 倍
- **TaskContract 进 AgentSpec**（Tianshu TaskContract 精髓）：`objective`（目标声明，
  防跑偏）+ `successCriteria`（完成判据，agent 据此判断何时收敛）。
  约束自由循环的行为边界——"HOW 自主、DONE 由契约定义"
- **`DIAGNOSIS_MODE=agent`**：manager 节点从固定 STEPS prompt 切到 TaskContract
  驱动自由循环（maxTurns=8，quotes ability 加入工具面）；DAG 的 collect/quality_gate/
  assumptions/observer/plan/trader/completeness/pm 节点照跑——自由循环只替换
  manager 节点内部，骨架保留
- agent 模式 prompt：TaskContract（objective/successCriteria）+ 全工具面动态列表 +
  输出 JSON 契约（与 DAG 模式同 schema，兼容 buildResult/缓存/SSE）
- **真实 MiMo 端到端**：`-DDIAGNOSIS_MODE=agent` 600519 light 诊股 →
  `mode=agent` 正确路由 → ask_analyst 被自主调用 3 次 → 自由循环在 maxTurns 内
  收敛（耗时较长符合预期——更高自治 = 更多工具轮次）
- 单测全量全绿（token 预算不影响固定 DAG 路径——budget=0 跳过判定）

### DataRouter：路由原则代码化（2026-11-07）

assessment 五·补6 路由决策表的代码化——agent 数据自感知从"撞了才知道"升级为"先问路"：

- **`DataRouterAbility`**（data/service，id=data-catalog）：
  `resolve_data`（K线日线深度/基本面记录数 → 结构化"该走哪条路"建议：
  本地命中/需采集/web_search 兜底）+ `request_collection`（触发单码采集，
  single-flight 感知，60s 超时）
- **意图分类器加数据/回测路由规则**："回测""数据覆盖""够不够""本地库"等
  问法 → CHAT（不劫持进诊断流）——chat 工具循环的 resolve_data /
  submit_backtest / request_collection 处理
- chat AgentSpec 扩至十组 ability（加 data-catalog）
- 端到端：/api/tools data-catalog 组两工具在面；
  "600036 本地有什么数据" → chat → resolve_data（不再被代码劫持进诊断流）
- 单测 IntentClassifierTest +2（数据/回测问法→chat）；全量五模块全绿

### 记忆系统：五类型 + TTL + FTS + agent 读写（2026-11-07）

cindy 四分类 + solon-ai TTL by importance 的融合设计（探查实读 → 完整分析报告）：

- **五类型分类**：`user`(偏好/永久) / `feedback`(纠错/永久) / `stock`(个股认知/30d) /
  `pattern`(跨票模式/30d) / `digest`(诊断摘要/7d, 内部不注入策展索引)
- **`MemoryStore`**（data/memory）：markdown shard 文件为真源（人可读可编辑）+
  SQLite FTS5 派生索引（可重建）+ TTL 过滤（expires_at 排除搜索/列表）
- **`MemoryAbility`**（chat 工具面十一组）：memory_search / memory_write /
  memory_list——agent 自主读写长期记忆；key 语义化防碎片化
- **诊断管线接线**：诊断完成后自动写 stock 认知 + digest 摘要（confidence→
  importance 映射，styleTag 标注来源风格——不隔离检索但标注视角）
- **记忆本体共享不挂 account_id**："茅台批价 1800" 不因哪个账户提问而改变；
  风格差异通过 styleTag 标注（跨风格检索发现盲点）；交易决策/偏好留在账号库
- 端到端：诊断完成后 stock + digest 记忆自动写入；chat memory_search 命中
- 全量五模块 306/55/15/52/106 全绿

### TUI 重写：JLine 3 终端客户端（2026-11-07）

TuiMain 从裸 BufferedReader 重写为 JLine 3（3.26.3）：
- **行编辑**：行内退格/光标移动不乱（旧实现中文输入退格易乱）
- **↑↓ 历史翻阅**：会话命令历史持久化到 `~/.free-harness/tui_history`
- **Tab 补全**：`/di` → Tab 补全为 `/diag`；全部 /命令可补全
- **终端适配**：JLine 正确处理 Windows/Linux/macOS 差异（旧实现裸 ANSI 在部分终端乱码）
- 布局优化：AttributedStringBuilder 替代手拼 ANSI 色码（类型安全）；backtest 结果
  改为逐行 metric() 渲染（收益/年化/回撤/夏普/胜率/交易数）；诊断完成加
  renderResult()（决策/置信/仓位/依据结构化展示）
- free.sh 启动脚本自动发现后端端口 + JLine 历史持久化

### 数据层剩余缺口清理（2026-11-07）

- **定期清理接线**：SchedulerModule cleanup 任务加 purgeExpiredMemories()——
  过期记忆（stock/pattern/digest TTL 到期）物理删除（purgeExpired 已有，此前无人调用）
- **PRAGMA 套装**：AgentApp SQLite URL 加 `foreign_keys=ON`（外键约束兜底）
- **原子写**（soloncode 纪律）：UserProfileStore / McpToolsService mcp.json
  改为 tmp+ATOMIC_MOVE——防崩溃写一半（SchedulerModule taskStatus 已有原子写）
- **评估修正**：诊断历史/缓存 JSONL 的 layout 实际已一致（appDir=DataLayout.dataRoot()，
  无需额外迁移）——此前误报为缺口

### 发行与部署（借鉴 soloncode）
- `maven-assembly` 产出 `free-harness-release.tar.gz/zip`：jar + start/stop/systemd + config 样例
- `setup.sh`（`curl | bash`）安装器：java 版本检查、下载解压、配置骨架生成、`--with-systemd` 可选注册
- 数据与程序分离：升级包只覆盖 `bin/`，`~/.free-harness/` 不受影响

### 诊断管线（此前迭代并入本版）
- medium 模式移除（仅 light/full）；辩论轮数 `DIAGNOSIS_DEBATE_ROUNDS` 0-4 可配置（默认 2）
- `PipelineContract` 键契约单一真源；完整性格控按模式+轮数取期望
- PM 决策契约扩展（核心依据/分歧裁决/失效条件/置信锚点）+ 决策-仓位一致性校验
- 7 分析师风格化（StyleDirectives）；Observer 双模式运行；风险辩论一轮一次产出三方
- token 计量（每次诊断输出自身 prompt/completion 成本）
