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
