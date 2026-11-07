# free-harness 升级为真 Agent：三项目评估报告

> 2026-11-04 · 基于 cindy / soloncode / Tianshu-harness 三个本地仓库的核心代码实读
> （cindy maker-core/memory/ghost、soloncode loop/talent/market、Tianshu CVM/Sensorium/TaskContract）。
> 目标：把 free-harness 从固定 DAG 诊断管线升级为真正的自主 agent。

---

## 一、三个项目画像

| | **cindy** | **soloncode** | **Tianshu-harness** |
|---|---|---|---|
| 定位 | 多设备个人 agent 平台（聚合 Claude Code/Codex/Pi 三种 harness） | solon-ai 之上的 **Java** 编码 agent | "认知执行环境 CVM"——编程 agent 运行时 |
| 技术栈 | TS monorepo（11K 文件） | **Java**（与 free-harness 同栈） | TS（4K 文件，2.3 万测试，测试:源码 ≈1:1） |
| 核心机制 | harness 适配层 + 记忆系统 + ghost 插件网关 + 定时模板 | Talent 工具分组 + Loop Engineering + 技能市场 | TaskContract + Sensorium + 信息素 + 交付门 + 75 个监督 hook |
| 一句话架构 | "多 harness 编排 + 文件型记忆 + 网关式工具发现" | "solon-ai 循环 + 注解工具 + cron 自动化" | "运行时持有目标/状态/证据的监督外环 + 工具内环" |

**关键区分**：cindy 和 soloncode 解决的是"agent 如何接入工具与生态"；Tianshu 解决的是
"agent 如何不跑偏、可验证、可收敛"——后者正是"从固定 DAG 变成真 agent"最缺的东西。

### 各项目核心文件索引

| 项目 | 核心代码 | 位置 |
|---|---|---|
| cindy | 会话编排 + harness 适配 | `packages/maker-core/src/session.ts`、`src/agents/{codex,pi,claude-code}/` |
| cindy | 记忆系统（本报告重点） | `packages/maker-core/src/memory/{types,manager,store,fts,flush-controller,system-prompt}.ts` |
| cindy | ghost 插件网关 | `packages/cindy-tools/src/ghost/mcpServer.ts`、`src/types.ts` |
| cindy | 定时自动化模板 | `packages/maker-scheduler/src/builtin-templates.ts` |
| soloncode | 工具分组（Talent 模式） | `soloncode-cli/.../loop/LoopTalent.java`、`config/ManagerTalent.java`（基于 solon-ai `AbsTalent` + `@ToolMapping`） |
| soloncode | Loop Engineering | `soloncode-cli/.../loop/{LoopTask,LoopScheduler,AutomationManager}.java`（6 基元：Automations/Skills/Connectors/State） |
| soloncode | 技能市场 | `soloncode-cli/.../market/{Market,MarketDetail,MarketManager}.java`（installs/stars/verified/security-scan） |
| soloncode | 嵌入 SDK | `soloncode-sdk-java/.../sdk/{SolonCodeClient,SolonCodeSession}.java`（子进程 + NDJSON 协议） |
| Tianshu | 任务契约 | `src/context/task-contract.ts`（objective/scope/constraints/successCriteria + 状态机 + regressionInventory） |
| Tianshu | 状态感知 | `src/agent/sensorium.ts`（6 维 0-1 向量 + measured/vacuous 质量标注 + 信息素信号） |
| Tianshu | 回合编排/工具管线 | `src/agent/{turn-orchestrator,tool-pipeline,coordinator}.ts`（1631/2242/2859 行） |

---

## 二、free-harness 现状基线

### 已有的"agent 基因"（不要低估）

| 基因 | 现状 | 对应三项目概念 |
|---|---|---|
| 工具循环 | `ResearchManager.chatWithTools`（3 工具、最多 3 轮）——全仓唯一一处 | Tianshu 工具内环（最简形态） |
| 运行时契约 | `PipelineContract` 模式感知键契约（单一真源 + 启动 fail-fast） | TaskContract 的"数据契约"半成品 |
| 确定性护栏 | `LLM_MAX_CONCURRENCY` 闸门、429/5xx 退避、`DIAGNOSIS_TIMEOUT_MINUTES` 整跑预算、`DiagnosisInFlight` 409、失败即弃不落缓存 | Tianshu 监督外环的雏形 |
| Token 可观测 | 每次诊断输出自身 prompt/completion token（`[token]` 日志 + 进程累计） | TurnBudget 的计量基础 |
| 记忆 | `DiagnosisMemory`（ticker×style 决策 + 反思 + 校准准确率） | cindy 记忆的单类型版 |
| 条件路由 | freeway flow `ExprEvaluator`（已实测支持数值比较，`debate_rounds>=N` 在用） | 动态编排骨架 |
| 评测基建 | `scripts/pm_eval.py`（决策熵/置信度跨度/失效条件覆盖率/基线对比） | agent A/B 对比的地基 |

### 四个差距（为什么还不是"真 agent"）

1. **"下一步做什么"由 JSON 图决定，不由 LLM 决定** —— 7 分析师固定并行全跑，
   无论标的是否需要（游资分析对茅台价值风格基本无用，但每次都跑 ~8.9K token）。
2. **工具面固定 3 个** —— DataFeed 20 个 adapter、KlineStore/FinDataStore/NewsCache
   的大量查询能力没有暴露给模型。
3. **记忆只有一条线** —— 没有用户偏好/流派反馈/跨标的教训的分类记忆，
   更没有"压缩即记忆"（被压缩内容沉淀为可检索但不自动注入的摘要）。

4. **没有终止条件与收敛检测** —— DAG 跑完就结束，"该不该提前停、是否在空转"
   没有运行时判断。

### 差距的精确刻画：内脏齐全，缺的是中枢的三个分区

用"内脏 vs 中枢"来刻画现状比"四个差距"更准确——而且它划出了**不该升级的边界**：

| 现有组件 | 生物隐喻 | 处置 |
|---|---|---|
| collect → quality_gate → 失败即弃 | **脊髓反射弧**：确定性、正确、快 | 保留。反射弧大脑化只会变慢变贵 |
| SchedulerModule（cron 自动诊断） | **脑干**：固定节律，无意识 | 保留为节律层 |
| `PipelineContract` | **脊柱**：数据契约传导 | 保留，升级为传导任务契约 |
| `DiagnosisMemory` 校准统计 | 内脏的**神经末梢**（信号已在产生） | 缺汇聚点，见下 |
| 7 分析师 / QualityGate / token 计量 / 辩论分歧度 | 内脏 + 丰富的神经末梢 | 同上 |

两个真缺口：

**① 感觉整合区缺失。** 内脏输出都在产生——质量评级、契约覆盖率、token 消耗、
校准准确率、辩论 conviction 分歧——但没有任何东西在运行中把它们**汇合成一个
状态向量**。QualityGate 给基本面打 D 级后，这个信号只被 Manager 一次性消费，
不会触发"换数据源重跑"或"降权"的反馈回路。内脏有末梢，信号没有汇聚点。
（这正是 Tianshu Sensorium 的本质：不是新传感器，是把既有 monitor 输出汇成 6 维向量。）

**② 大脑皮层缺失（deliberation）。** "这只票需要浅筛还是深挖？游资维度有没有用？
第 2 轮辩论值不值得跑？"——这些决策全部在**设计时**（写 JSON 图时）做死，
没有一个是**运行时**根据标的实际情况做的。`light/full` 是仅有的粗糙代理。

### 中枢不是一个东西，是三种机制——机制性质完全不同

Tianshu 最关键的架构纪律（实施时必须守住，混掉就是绝大多数 agent 不可靠的根源）：

| 分区 | 职责 | 机制 | 为什么 |
|---|---|---|---|
| **调度** | 这只票跑哪些器官、跑几轮 | 可以交给 **LLM** | 选择是判断题 |
| **状态** | 目标、约束、已验证什么 | 必须**运行时持有**（TaskContract） | 永远不要相信模型"记得" |
| **监督** | 预算熔断、空转检测、交付门 | 必须**确定性代码** | 永远不要让 LLM 自评"我该停了" |

让 LLM 自判"我是不是该停了"= 把监督也交给调度层 = 成本与空转失控的根源。

### Freeway 原生承载：中枢做成新型节点，不另起大脑

Freeway flow 已有拦截器（`FlowInterceptor`）、条件路由（`ExprEvaluator`）、
可重入的 `eval`。中枢可以实现为一种**新型节点**（`cortex` 节点）：节点内部跑
agent 循环，循环的**工具就是子图**（现有 DAG 片段作为可调用器官）。
现有反射弧原样保留，皮层长在同一套神经基质上——不需要两套运行时。

---

## 三、可吸收设计清单（按可行性排序）

### 第一梯队：直接可移植（1-2 周级）

#### 1. soloncode 的 Talent 工具分组模式 【同栈，移植性最高】

solon-ai 的 `AbsTalent` 把工具按能力域分组为类，方法用 `@ToolMapping` 注解声明，
**JSON schema 由注解自动生成**。free-harness 现在的 `LlmClient.Tool` 是手写 Map schema
（`ResearchManager` 每个工具 8-10 行样板）。

**落地方案**：`@AgentTool(domain="kline", desc="...")` 注解 + 反射扫描 Freeway IoC 容器，
让 `free-harness-data` 的查询能力（K线/财务/新闻/资金流/龙虎榜/板块）以注解方式批量暴露。
**不引入 solon-ai 依赖** —— Freeway 自己 ~200 行即可实现该模式（注解解析 + schema 生成 + 分发）。

#### 2. cindy 的 ghost 网关模式 【解决工具面爆炸】

20 个 adapter + 十几种 Store 若全暴露，几十个工具的 schema 会撑爆 system prompt
且模型选择准确率下降。cindy 的解法（`cindy-tools/src/ghost/`）：

- 工具面**恒定 4 个**：`ghost_list`（花名册）/ `ghost_info`（详情+配置评估）/ `ghost_manual`（用法）/ `ghost_call`（调用）
- 插件装/卸即时反映在返回**内容**里；工具名/schema 版本内恒定
- **安全设计**：agent 只能"选择"配置动作，动作引用由 Host 生成，密钥类动作只由 Host 执行——agent 永远看不到 secret

**落地方案**：`data_catalog`（列数据域 + freshness + 适用场景）+ `data_query(domain, params)` 两个工具。
free-harness 的数据层天然分层（DataTopic 枚举 + DataSpec），目录即枚举。

#### 3. cindy 的记忆分类模型 【4 curated + digest】

`maker-core/src/memory/types.ts` 的设计取舍注释本身就值得读：

- **4 类 curated**（`user/feedback/project/reference`）：LLM 可写（`memory_write` 工具自带 enum）+ 进 `MEMORY.md` 索引 + 自动注入 system prompt
- **1 类内部 `digest`**：压缩时被丢弃内容的摘要沉淀——**可写入、可 FTS 检索，但排除出索引、不自动注入**（"不撑大上下文、不污染 curated 记忆"）
- 分片 = 单个 .md 文件（frontmatter 仅 title/description/type/updatedAt 四字段，保留人手可读）
- filename slug 强制 `[a-z0-9_-]`，避免 LLM 用中文当文件名
- per-workdir Store 池 + git 集成的 scope 解析
- review 用最便宜的模型 one-shot（≤200 词建议，60s 预算）
- flush-controller：**压缩前先刷记忆**（"压缩即记忆"）

**落地方案**：`DiagnosisMemory` 升级为三类：
`style_feedback`（该流派下 PM 的历史偏差）、`ticker_profile`（个股长期特征）、
`digest`（每次诊断被裁剪掉的辩论细节——现在丢了就丢了）。
H2/SQLite 已有，FTS 用 SQLite FTS5。

### 第二梯队：核心改造（3-4 周级）

#### 4. Tianshu 的 TaskContract 【"真 agent"的定义性设计】

`src/context/task-contract.ts`：把任务从对话历史里拿出来，交给运行时持有：

```
TaskContract {
  objective          // 标的+流派
  scope              // 涉及的数据域
  constraints        // 风格约束（单票上限/止损容差——现在散落在 prompt 里的东西）
  successCriteria    // 可核验标准
  status             // exploring → planning → executing → verifying → ready_to_deliver / blocked
  regressionInventory // 可 grep 验证的功能锚点（重构后必须仍存在）
  planConstraints    // 计划文档"反目标"章节广播给 worker
}
```

精妙之处：
- 约束从用户散文**启发式抽取**（`不要|禁止|必须|不可以|不能` 标记词 + 分句）
- `regressionInventory` 是**可执行验证**而非声明：deliver 前逐项核验，未覆盖项留痕报告
- 问候语/非行动性消息识别（`GREETING_WORDS`/`CONTINUATION_PATTERN`）避免为寒暄建契约

**落地方案**：诊断契约 = `{ objective: 标的+流派, constraints: 风险profile+门禁,
successCriteria: [安全边际数字必须溯源, 失效条件必须可执行, 数据口径必须 QFQ 对齐] }`。
**`PipelineContract` 已是"运行时持有契约"的雏形，这是把它从"数据契约"升级为"任务契约"**。

#### 5. Tianshu 的 Sensorium 降维版 【零 LLM 成本的状态感知】

`src/agent/sensorium.ts`：6 维 0-1 向量（momentum/pressure/confidence/stability/...），
**纯从已有 monitor 输出计算，零 LLM 开销**。两个可直接照搬的细节：

- **measured/vacuous 质量标注**：0 改动时 confidence 返回 1.0 是"空虚真值"，
  数值本身无法区分"实测良好"与"无数据回退"——排查型会话的 confidence 恒 1.0
  会静音下游消费。每个维度标 `measured | vacuous | no-data`。
- **信息素（stigmergy）**：给文件路径沉积带半衰期的信号
  （`fragile/dead-end/entry-point/coupling-hub` + 五常美德信号），
  后续回合读到路径时信号生效。

**落地方案**：诊断版 6 维 = token 预算消耗（我们已有计量）、数据质量（QualityGateService
评级）、契约覆盖率（CompletenessGate）、记忆校准准确率、辩论分歧度、验证覆盖
（失效条件是否可执行）。信息素沉积在**标的**上：
"该标的的历史诊断反复死于'增速下移'"（dead-end）、"财报日前后波动大"（fragile）。

#### 6. Agent Loop 内核 【把 DAG 从"剧本"降级为"备选剧目"】

核心循环 ~300 行 Java：

```
while (budget > 0 && !contract.done) {
    LLM(tool_call) → execute → observe → update sensorium/contract
}
```

DAG 的节点变成**工具**：`run_analyst("fundamentals")`、`run_debate(...)`、`check_data(...)`。
LLM 决定调用哪些、跑几轮、何时停。DAG 的 light/full 保留为"预编排快速模式"。

Tianshu 的两个守护直接搬（**不是可选项，是前置条件**）：
- **TurnBudget**：token/步数双预算——复用我们的 token 计量 + `DIAGNOSIS_TIMEOUT_MINUTES` 模式
- **收敛/空转检测**：Tianshu 用窗口阈值（`b1ReadOnlyLimitForWindow`/`isB2ConvergingRecently`）
  检测"只读空转"与"近期收敛"；连续 N 轮无新信息 → 强制进入 verify 阶段

### 第三梯队：长线（6-8 周分期）

#### 7. 交付门（deliver_task）

Tianshu 的核心论点：模型能力上限 ≠ 运行行为。没有交付门的 agent 改完代码
"留下一句应该修好了"。交付门做**归属限定的安全提交**：所有权/跨会话冲突/版本一致性
不合格就拦下；验证缺口如实披露但不阻断、也不冒充质量背书。

诊断版交付门：数字溯源核验（报告里每个百分比能在数据工具输出里找到）、
失效条件可执行性检查、价值风格的边际算法必须是报告里出现过的那个。
free-harness 的 `CompletenessGate`+`QualityGateService` 已是半成品。

#### 8. 流派 Skill 化（cindy skill 加载 + soloncode 市场）

把 `InvestStyleProfile` 从 4 个硬编码 record 升级为可安装 SKILL 包
（prompt 片段 + 权重表 + 门禁参数 + 校准历史），用户可自建
"价值-红利增强"这类混合流派。soloncode 的市场元数据
（installs/stars/verified/security-scan）是分发形态的参考。

#### 9. 定时自主任务（cindy 模板 + soloncode Loop）

free-harness 的 `SchedulerModule` 已有 cron 自动诊断。两个升级方向：
- cindy 的**模板设计原则**：产出必须是可交付物（报告），不是提醒；数据来源只限
  agent 本来有权限的范围；约束写在模板 prompt 里（"只修复有明确失败证据的问题，
  采用影响面最小的改法，避免顺手重构"）
- soloncode 的 **State 基元**：每个循环任务有独立持久状态目录（`.soloncode/loops/<id>/`），
  跨次运行可累积

---

## 四、明确不吸收的

| 不吸收 | 原因 |
|---|---|
| cindy 多设备/远程桌面/device-link/IM 通道 | 与股票诊断场景无关 |
| cindy 聚合外部 harness（cc/codex/pi） | free-harness 自有 LLM 层且已深度定制 |
| soloncode 的 workspace/git/file 工具 | 编码场景专属 |
| soloncode 直接依赖 solon-ai | free-harness 有自己的 Freeway 框架；**借模式不借依赖** |
| Tianshu 的 LSP/typecheck 集成 | 编码专属；但"编译器即验证器"思路可映射为
  "数据一致性校验器"（QFQ 口径事故正是这类问题） |

---

## 五·补：Web Search / Fetch 能力（三项目探查 + 吸收设计）

### 三项目实况（已读源码验证）

| 项目 | web 能力形态 |
|---|---|
| **Tianshu** | **完整自研客户端链**。`web_search`：后端链（DDG 抓取零配置 → Brave/Tavily/Bing/博查/Serply 凭据后端），首可用非空胜出；**跑题守卫**（HTTP 200 但无一相关 = 静默错误→落穿，全落穿时降级标注返回）；每后端 15s 超时。`web_fetch`：URL 校验→缓存(2天)→直连→HTML→markdown→质量判败→Playwright 渲染→Jina 兜底→写缓存；**SSRF 守卫含 IPv4-mapped/NAT64/6to4 过渡前缀镜像**（防 `::ffff:0:169.254.169.254` 打云元数据，issue #116）；批量≤10 URL、50K 截断。`web_crawl` 复用管线 |
| **cindy** | **委托模型服务商服务端搜索**：内置 web search 插件 = 用 2048-token 小模型调 Anthropic `web_search_20250305` server tool（经自家网关），解析出 `<url>\|摘要` 行；另有 172 个站点专属 browser recipe（opencli-vendor）。**不自研爬虫** |
| **soloncode / solon-ai** | **框架层全套**：`solon-ai-talent-web` 的 `WebfetchTalent`（JSoup+Flexmark，YAML front matter，30s/120s，5MB 硬限，format=md/text/html）、`WebSearchDriverTalent`（SERPER/BING/BAIDU 驱动）；`solon-ai-rag-searchs` 有 Tavily/Bocha/Baidu Repository；`solon-ai-harness` 的 `WebToolStrategy` = web 工具的 HITL 权限治理（高风险域名黑名单 + 规则引擎）。soloncode 本体零内置，经 Talent 接入 |

### 关键新变量：DeepSeek Search/Fetch API（实测）

`POST /v1/tools/search` + `POST /v1/tools/fetch`——独立 REST 接口（非 chat tool）：
- **与 LLM 同 base URL、同 Bearer key**（free-harness 零新增凭据；但须实测 base 网关是否代理——实测 MiMo 网关 404、MiMo key 在官方端点 401）
- Search 支持 `site:/lang:/after:/before:/"..."` 操作符（对财经核查极有用：`site:csrc.gov.cn after:2026-09-01`）
- 响应自带 **rerank_score(≥1.5 优质) / authority(≥3 极权威) / date / summary(600-800字"给模型阅读")** —— 天然适配股票研究的新鲜度+可信度加权
- 计费 5元/1000 次**成功请求**（失败不计费），QPS 100/25

### 吸收设计（优先级序）

1. **DeepSeek 后端（首选，~200 行）**：`DeepSeekSearchBackend`/`DeepSeekFetchBackend`——base URL 取 `SEARCH_API_BASE`（缺省 api.deepseek.com，与 LLM_BASE_URL 解耦，兼容网关用户）；`isAvailable()` 用一次探测缓存（404/401 → 跳过）。**rerank_score/authority 进结果行**，供分析师与 PM 加权引用
2. **后端链（Tianshu 模式，~200 行）**：`SearchBackend` 接口 + 链式执行 + 可用性跳过 + 错误累积；次选 DDG 抓取（零配置兜底）、可选 Bocha/Tavily（`WEB_SEARCH_BACKENDS` 配置）
3. **抓取管线（solon-ai WebfetchTalent 为主参考，~150 行）**：直接抓取走 `AgentHttpClient`（复用限流/重试/charset）+ **SSRF 黑名单含过渡前缀镜像** + 5MB/50K 截断 + HTML→文本；**DeepSeek Fetch 做服务端兜底**（SPA/反爬页面由 DeepSeek 服务端抓，免 Playwright）；SQLite 缓存 2 天 TTL（复用 AccountStore 模式）
4. **治理（solon-ai WebToolStrategy 参考）**：fetch 的 SSRF 黑名单为内置规则；`WEB_TOOLS_ENABLED` 总开关；诊断 agent 经 ghost 网关暴露 `web_search`/`web_fetch` 两工具
5. **割舍**：Playwright 本地渲染（Jina/DeepSeek Fetch 兜底覆盖 SPA）；web_crawl（二期）；cindy 式站点 recipe 库（与场景不符）

**净收益**：补实测暴露的"证据不可核验"短板——政策原文（site: 过滤）、公告核验（after: 时效过滤）、authority/rerank 加权直接进 PM 上下文。

## 五、前置特性：多账户（自选/持仓连着账户，SQLite 落库）

升级 agent 的前置条件之一：诊断的"约束"必须有主人。当前自选（`store/watchlist/cn.json`）
与持仓（`portfolio.json`）是**全局单份**，没有账户概念。落地为多账户后，
TaskContract 的 `constraints`（风格、风险 profile、持仓现状）有了天然来源——
**内脏有了主人，中枢才有决策对象**。

### 存储决策：进 freeway.db（SQLite），不再新增 JSON 文件

项目实际已全面运行在 SQLite（`store/sqlite/freeway.db`，1.9 GB，9 张表：
kline_*、fin_data、factor_daily、data_coverage、corporate_events + `_migrations`；
`FinDataStore`/`KlineStore` 注入同一 `com.jujin.freeway.db.Database`，
建表惯例 = 构造器 `ensureTables()` + `CREATE TABLE IF NOT EXISTS`，
事务 = `db.transactional(...)`）。AGENTS.md 里"H2 fundamentals"的描述已过时
（H2 文件是遗留）。借鉴 cindy（better-sqlite3 按域分表）与 Tianshu：**状态进库，文件只留配置**。

新表（由新 `AccountStore` 在 data 模块 `ensureTables`，全部跟随现有 snake_case 惯例；
金额列用 TEXT 存 BigDecimal，避免 REAL 漂移）：

- `accounts(id PK, name, invest_style, initial_cash, created_at)`
- `account_watchlist(account_id, code, added_at, PK(account_id, code))`
- `portfolio_holdings(account_id, code, name, shares, cost_basis, PK(account_id, code))`
- `portfolio_trades(id AUTOINCREMENT, account_id, trade_date, code, name, decision,
   position, price, shares, fee, reason, created_at)` —— 与现有
   `PortfolioService.Trade/Holding` record 字段一一对应

### 语义要点

- **自选股的两个消费方必须分开**：数据采集（DataCollector/Bootstrap/SectorDerived，
  系统级）吃 **`SELECT DISTINCT code FROM account_watchlist` 并集**；用户诊断面吃
  **按账户**。不保留独立全局列表——两份列表必然漂移。
- **账户绑定 investStyle**：诊断带账户时风格自动取账户配置（`?investStyle=` 覆盖参数
  保留、优先级更高）；SchedulerModule 的 auto_diag 升级为"逐账户 × 各自风格 × 各自自选"。
- **交易原子性**：`execute` 的成交 = 插 trade + upsert holding + 更新现金，
  包进 `db.transactional(...)`——JSON 时代的锁只是防写坏，跨文件从无原子性。
- **一次性幂等迁移**：accounts 表空且旧 JSON 存在 → 旧 `watchlist/cn.json` +
  `portfolio.json` 灌入 default 账户 → 旧文件改名 `.bak`。HK/US 遗留文件不迁移
  （A 股单市场后即死数据）。
- **向后兼容**：API/CLI 不带 account 参数 = default 账户。

### 改造面

新增 `AccountStore`（data 模块，建表+迁移+CRUD+`allWatchedCodes()`）；
`WatchlistStore` 退役为其内部细节（11 个调用方按语义改道：采集方走并集、分析方走账户）；
`PortfolioService` 加 accountId（3 个调用方）；路由 `GET/POST /api/accounts`、
账户化的 watchlist/portfolio/execute；CLI `-a` 选项 + `fa account`；
前端账户切换器（Pinia account store + HomeView 按当前账户渲染）。

### 后续（不在本期）

诊断历史 JSONL（`DiagnosisStoreV2`）与记忆 .md（`DiagnosisMemory`）也可迁 SQLite——
cindy 的 FTS5 记忆检索（`maker-core/src/memory/fts.ts`）是现成范式；
等多账户稳定后作为独立迁移做。

## 五·补2：cindy 运行时守护层深挖（maker-core/agents/shared）

第一轮吸收了记忆与 ghost 网关。这次深挖 `maker-core/src/agents/shared/`（cindy 的
agent 运行时守护层），发现的东西**比记忆系统更直接命中 free-harness 的"中枢"缺口**。

### 1. ToolLoopGuard — 四层死循环检测（最高价值，cortex 前置件）

`agents/shared/loop-guard.ts`，~400 行，阈值全部来自真实事故实锤：

| 层 | 判据 | 抓什么 | 阈值出处 |
|---|---|---|---|
| 1 快路径 | 连续 N 次 name+input+output **一字不差** | 机械重复 | 4 次 |
| 2 滑窗 | name+input 指纹（**不含 output**）滑窗 12 内 distinct ≤2 | output 每次都变的重复（带时间戳的命令反复跑）、ABAB ping-pong | ≈ OpenHands Stuck Detector 的 6-cycle 阈值 |
| 3 轮转 | 16 窗 distinct ≤4 | 3-4 个调用轮转（ABCDABCD…）——第 2 层 distinct=4 漏网 | **实锤：xai/grok 单 turn 在 4 个 Grep 里轮转 1000+ 次**（2026-08） |
| 4 契约错误 | 同工具+同类参数错误连续 3 次 | malformed 参数每次 input 都不同→指纹恒新，1-3 层全漏 | 同类契约错误第 3 次就止损 |

配套细节（都是踩坑出来的）：
- **节奏排除**：距上次调用 ≥30s（或结果间隔 ≥30s）= 模型在等外部进度（查 CI、sleep 后再查），不计入 1-3 层——模型可能一次发多条相同等待命令再排队，发出时刻挨着但每条实际等了很久
- **最终上限**：非节奏完全相同调用连续 30 次、相同结果持续 60 分钟 → 不经复核直接判定
- **纯读侦查白名单**：128 次完成读取、≤32 种指纹、≥90% 结果重复 ≥4 次、无写入 = 合法深度排查，不误判
- **契约错误长度门**：600 字符以下才参与分类——"连续编辑三个含同款错误文案的文件"不是契约错误风暴

**ToolLoopMonitor（复核层）**：疑似判定不直接停——转辅助模型复核（证据包 12 条调用，20s 超时，每 turn ≤3 次预算，复核放行后 20 结果宽限期，模式被打破则进行中复核作废）。**只有最终上限或复核明确 stop 才中断。**

**为什么是 P0**：评估文档已把"收敛/空转检测"列为 cortex 前置条件（Tianshu TurnBudget 之外的第二半）。cindy 这套四层 + 复核的实锤阈值直接可移植成 Java——这就是那个前置件的完成形态。

### 2. AutoReview 三态判定（allow/block/ask + unavailable）

`auto-review-decision.ts`：审阅器没跑起来（缺 delegate/超时/抛错）≠ 模型判动作危险。
issue #1574：两者被压成同一个 `block`，"基础设施故障，Auto 档整个不工作"被**静默永久拒绝**。
修复：模型判 block 静默（喂 reason 给模型）；**unavailable 降级成 ask** 弹用户 + 会话级一次性提示（去重器——逐条提示会把 Auto 档退化成比 Ask 更烦）。

直接适用：free-harness 的 web 工具审批与未来 cortex 权限层。`WEB_TOOLS_ENABLED` 关闭时返回的"已禁用"就该是 unavailable-ask 语义，而非静默失败。

### 3. AutoReview Core — harness 无关的确定性风险分类器

`auto-review.ts`：静态 `auto-approve`（安全证据充分）→ 其余交 AI 判 allow/block/ask。
最有价值的是**残口哲学**：PATH 污染（`ls` 可能是木马）、恶意 .git/config（`diff.textconv` 让无害 argv 跑任意程序）、DNS rebinding——**静态不可判的明确划为残口**，写明缓解层在别处（env 构建层/仓库信任层/网络出口层），不在审查层硬兜底。"强行兜底要么无效、要么把 auto-approve 全毁掉"。

启示：free-harness 的数据工具面（全部只读）静态可放行；未来 cortex 若接交易类工具，残口清单的写法是模板。

### 4. 上下文超限三分类（不可合并）

`context-overflow-error.ts`：**过载**（自动退避重投）/**网络**（自动重连）/**超限**（压缩上下文或新会话——重试必然原样再撞同一个 4xx）三类刻意不合并判定。free-harness 现在把错误单一处理（429/5xx 退避、其余失败），cortex 长会话必须加第三类。

### 5. AutoCompactController — fire-once 压缩判定

usage 快照驱动、turn 结束时触发一次；同模型三条独立状态（compact / overflow rebuild / needsRollover）；**确定性压缩失败**（空摘要、compact 路径 invalid-request）分类——这类失败换窗而非重试。cortex 长循环 PM 输入 30-50K token 时直接需要。

### 6. 记忆补充细节（第一轮吸收的完善）

- **两段注入**：`MAKER_MEMORY_RULES`（静态用法文案，教 LLM 怎么写记忆）与 `MEMORY.md` 索引（每次新 session 快照拼入）是**不同性质的段**
- **flush-before-compaction**：压缩前先刷记忆（"压缩即记忆"的执行顺序保障）
- **敏感信息脱敏先于截断**：`error-redaction.ts` —— "发送方必须先脱敏再截断"，顺序反了跨截断点的凭证才完整

### 7. 事件协议（cortex SSE 的对齐目标）

`types/events.ts` 18 类事件：`tool_use/tool_result/tool_result_full`（精简与完整双份）、`interaction_request`（permission/ask_user_question/plan_review 三合一统一交互类型）、`compact_boundary`、`turn_diff`、`agent_task_update`（子 agent 观察）。设计原则："UI 能通用消费"；vendor 不识别的消息 warn 后静默丢弃。

### 吸收优先级

| 级 | 项 | 落点 |
|---|---|---|
| ✅ **P0 已实施** | ToolLoopGuard 四层 + 节奏排除 + 最终上限 + 纯读白名单（`data/web/ToolLoopGuard.java`，增量 onResult API，15 项单测含故障注入验证） | cortex 阶段 2 的前置件已就位 |
| **P1** | 上下文超限三分类（并入 LlmClientDefault 错误处理） | 长会话必需 |
| **P1** | AutoReview 三态（unavailable→ask + 会话级一次性提示） | web 工具审批 + cortex 权限层 |
| **P2** | AutoCompact fire-once 判定 | cortex 长循环 |
| **P2** | flush-before-compaction（记忆子系统二阶段） | 记忆与压缩接壤时 |
| P3 | 事件协议对齐（18 类） | cortex SSE 设计时参照 |

## 五·补3：工具调用与 MCP 集成（soloncode/solon-ai + cindy 探查）

### soloncode / solon-ai：框架级三层统一（已读源码验证）

**统一抽象是 `FunctionTool` 接口**（`solon-ai-core/.../chat/tool/FunctionTool.java`）：
`name/description/inputSchema()/returnDirect()/call(Map)->ToolResult`。三种来源全部实现它：
1. **注解式**：`@ToolMapping` 方法 → `MethodFunctionTool`，schema 由 `ToolSchemaUtil.buildInputSchema`（@Param + 类型反射生成 JSON Schema，含 OpenAI strict 校验）
2. **MCP 式**：`FunctionToolDesc`（solon-ai-mcp）——**MCP 的 JSON Schema 不二次建模，字符串透传**，执行器就是闭包 `args -> callTool(name, args)`
3. **编程式**：`AbsTool`（addParam 累积后惰性生成 schema）

**路由器就是一个扁平 Map**（`ModelOptionsAmend.tool(name)`）；聚合点是 `TalentUtil.activeTalents()`——每轮请求 prepare 时遍历启用的 Talent 注入指令块 + merge 工具。执行统一走 **ToolChain 拦截器链**（可插 HITL），末位 handler 即 `FunctionTool.call`。

**MCP client**（`solon-ai-mcp/.../client/McpClientProvider.java`）：
- 配置 POJO `McpServerParameters`（type/url/command/args/env/headers/enabled/allowedTools/disallowedTools）——Claude Desktop 风格 `mcpServers: {name: {...}}`；`McpTypeResolver` 把 stdio/local/sse/streamable 等别名收敛为三种传输
- 三种传输：STDIO 子进程 / SSE / Streamable HTTP；懒连接 + 心跳 ping 指数退避 + `executeWithRetry` 传输错误自动重连
- 工具发现：`getToolsDo()` → `client.listTools()` → `FunctionToolDesc(name, 透传 inputSchema, doHandle=callTool)`；结果缓存 + toolsChange 监听失效

**HITL 权限三段式**（框架层）：
- `PermissionEngine` 规则引擎：priority 排序、同 priority 下 DENY > ALLOW > ASK、`PermissionRule` 支持参数匹配器
- 策略类：`BashToolStrategy`（命令注入 `$(`/反引号防御、特权黑名单、只读命令 `BashCommandClassifier` 自动放行）、`WebToolStrategy`（域名黑名单——上一轮已参考）
- **HITLInterceptor 批量挂起/恢复**：整批 tool_calls 有一个未决 → 全部挂起（session pending，零执行）发审批卡片；审批后**复用原 tool_calls UUID** 继续 ACTION 不重跑 REASON（防 callId 漂移决策失配——踩过坑的注释）

**McpGatewayTalent 四阶段降级**（工具数量爆炸的廉价解）：
≤8 全量平铺 / ≤40 摘要+`get_tool_detail` / ≤100 只报名单 / >100 折叠成 `search_tools`+`call_tool` 代理——纯 prompt 文本 + 2~3 个代理工具。

**AI 自举配置**（`ManagerTalent`）：`add_mcp_server`/`add_model` @ToolMapping——运行时 `engine.addMcpServer` 生效 + `settings.saveToFile()` 持久化。

**插件 SPI**：`HarnessExtension` 五钩子（onAttach/onDetach/onAgentBuild/onInput/onRequestAssemble），`Solon.context().subBeansOfType(HarnessExtension.class, engine::addExtension)` 自动挂载；`AgentMcpExtension` 做 per-agent MCP 视野隔离（作用域限定，防静默越权）。

### cindy：两套并行工具出口 + 治理细节

**两套出口**：(a) 常驻 in-process MCP server（lizi-mcps 系，`type:'sdk'` 直接塞 Claude SDK config，零进程）；(b) ghost 总机把 N 个第三方插件收敛成 4 个固定工具。自定义 MCP **只支持 http/sse 远程**（不支持 stdio），bearer token 走 safeStorage。

**ghost_call 路由真身**（`GhostPipeDispatcher`，653 行）：资格审（未装/未启用/无此名/已熔断，错误码带自愈文案）→ 幂等 spawn → callId(UUID) 配对 + **交卷验身**（派给谁就只有谁能交）→ 结构化回传永不 reject → 崩溃/熄灯时在途调用全部收卷。

**治理细节**（都是踩坑产物）：
- **崩溃窗口熔断**：60s 内 3 崩 → fused（防坏插件拖垮会话）
- **nodeRuntimeBroker 限额**：按需启动 + 闲置 2 分钟自动关闭 + 有界重试（250/750ms）+ pending≤32 + 单请求 256KB + stdio 单行 1MB
- **null-prototype map** 防 `__proto__` 注入；**同名先注册者胜**（防用户自定义 MCP 冒名顶替内置）
- **审批策略单一真源**（`mcp-tool-approval-policy.ts`）：只读白名单精确到 `server::tool`（禁 wildcard——`ghost_call`/`call_tool` 这类聚合入口的风险取决于内层 action）；插件按 manifest `approval: auto|each-call` + receipt（auto 需用户确认过；each-call 丢弃会话级"总是允许"）；**绝不按前缀放行**；fail-closed
- **渐进披露**：lizi-mcps 主流形态是 `list_tools`+`call_tool` 两工具 + per-domain registry——工具再多不撑爆 LLM 工具列表
- **防 TOCTOU**：清单一次 bounded 读取出 SHA-256，禁止二次读盘配对
- **共享网关会话上下文双口径**：闭包 ctx 优先、AsyncLocalStorage 兜底；**不许信任工具入参自报身份**（Codex 串号案例）

### 吸收设计（优先级序）

| 级 | 项 | 来源 | 落点与难度 |
|---|---|---|---|
| ✅ **P0 已实施** | `ToolDef` 统一抽象（builder 式，含 legacy Map schema 桥接 + readOnly 标记）+ `PermissionEngine` 规则引擎（内置段 priority≥100 压用户段、DENY>ASK>ALLOW 收敛、参数匹配器可写类别输出）+ `HitlBatchGate` 批量门禁（整批挂起零执行 + 复用原 call id + 预决策覆盖引擎）— `data/tools/` 包，单测 21 项 | solon-ai FunctionTool/harness | 全部落地 |
| ✅ **P0 已实施（守护）** | ToolLoopGuard 四层（前批已交付）| cindy loop-guard | 15 单测 |
| ✅ **P1 已实施** | MCP client（官方 Java SDK 0.14.1，三传输全支持）+ `McpToolsService` 门面（配置三形态/后台预热/热重载/工具数上限）+ `GET /api/tools` 与 MCP 状态路由 — `data/mcp/` 包，单测 24 项（含真实 stdio 子进程实跑） | solon-ai McpClientProvider | schema 透传 + 懒连接 + 自愈重连全部落地 |
| ⏳ **P2 待实施** | 网关四阶段降级（≤8 平铺 / ≤40 摘要 / ≤100 名单 / >100 代理两工具）| solon-ai McpGatewayTalent | 当前用 `MCP_MAX_TOOLS=24` 硬截断兜底；**本轮后落点明确 = McpExternalAbility.tools(Bindings)**，升 P1（见 五·补4） |
| ⏳ **P2→P0 待实施** | 审批策略单一真源（聚合入口按内层 action 裁决、禁前缀放行）+ AI 自举配置 | cindy approval-policy / soloncode ManagerTalent | 原依赖"ToolDef 普及"已满足（本轮 chatWithTools 切换 + ToolRuntime 唯一 choke point 建成），升 P0/P1（见 五·补4） |
| **P3** | HarnessExtension SPI / per-agent MCP 视野隔离 | soloncode | 依赖 P0 + 多 agent 场景 |

### 防御细节清单（整段值得抄进 cortex 设计文档）

1. 恢复必须复用原 assistant 消息的 tool_call id（决策失配防护）
2. 一批中有一个未决 → 整批挂起（部分执行不可回滚副作用防护）
3. 聚合入口（ghost_call/call_tool）禁 wildcard 放行——按内层 action 裁决
4. 不按前缀/namespace 放行——品牌 ≠ review 过
5. 共享网关 + 多会话：tool-call 时从请求元数据恢复 ctx，不信任入参自报身份
6. 密钥永不进 process args（env 注入 + method 白名单）
7. 脱敏先于截断（顺序反了跨截断点凭证才完整）
8. 清单读取防 TOCTOU（一次 bounded 读出 hash）

## 五·补4：概念模型落地（Harness/Ability/Tool/Agent）+ 三项目 harness/ability/tool 对照

### 概念表（用户给出）与本项目落点（2026-11-05 已实施）

| 概念 | 一句话 | 落点 |
|---|---|---|
| **Harness** | 决定 agent **怎么跑**（循环/会话/审批/推送/实验），并**持有**能力池 ×1 | freeway 容器+既有装配（不建空壳类）；两个缺失职责落成显式类型：**能力池=`AbilityRegistry`**、**守卫调度=`ToolRuntime`**（PermissionEngine+ToolLoopGuard 首次接入运行时） |
| **Ability** | 一个领域的完整本事，有边界、有"何时用" ×N | `data/ability/Ability` SPI（id/title/whenToUse/tools(Bindings)）；首批 3 实现：market-data / web-research / mcp-external |
| **Tool** | 能力对模型露出的一个具体动作 ×M | `data/tools/ToolDef` 成为唯一形状（`LlmClient.Tool` 删除，`chatWithTools` 改收 ToolDef；`WebToolsService.LlmTool` 影子 record 消失） |
| **Agent** | 从能力池里**选出**的组合——不是容器，是**选择结果** M:N | `data/ability/AgentSpec`；实例：`research-manager = [market-data, web-research, mcp-external]`（诊断）与 `chat = [quotes, portfolio, diagnosis-history, market-data, web-research, mcp-external]`（对话，2026-11-06 接入） |

接线结果：诊断 manager 工具循环 = `AgentSpec → AbilityRegistry.resolve(spec, Bindings) → ToolFace → ToolRuntime.dispatch`（权限裁决 → 执行 → 循环守卫；SUSPECTED 注入警告让 LLM 自纠，HARD 抛 `AbortedException` 终止整轮并闩住）。单测 +31（AbilityRegistry 8 / ToolRuntime 8 / guard 迁包 15）。

### 三项目 harness / ability / tool 值得吸收清单（本轮评估）

**Harness 层**

| 项 | 来源 | 现状 | 判定 |
|---|---|---|---|
| ✅ **已实施** 审批策略单一真源（`Ability.autoAllow` 缺省只读放行/写待审批 fail-closed；MCP_APPROVAL 旋钮） | cindy approval-policy | ToolRuntime 按 owner 裁决，PermissionEngine 降为用户显式规则层 | 审批真源 = Ability 声明，不散落在分发代码 |
| ✅ **已实施** HITL 挂起/恢复（复用原 call id，单调用粒度） | solon-ai HITLInterceptor | chat 工具循环：PendingApprovalException → ChatHitlStore → POST /api/chat/hitl/respond → chatWithToolsResume；诊断循环维持"ASK=待审批文本" | 批量挂起（多 tool_calls 整批）与前端审批卡片 UI 未做 |
| ✅ **已实施** AI 自举配置（`POST/DELETE /api/tools/mcp/servers` → 持久化 mcp.json + 热重载；内联模式拒绝写） | soloncode ManagerTalent | 实测 round-trip 通过 | 设置页表单即用 |
| ✅ **已实施** 网关四阶段降级（≤24 平铺 / 25-100 桩 schema+`mcp_tool_detail` / >100 `mcp_search_tools`+`mcp_call_tool` 两代理） | solon-ai McpGatewayTalent | 落点正是 `McpExternalAbility.tools(Bindings)`；MCP_MAX_TOOLS 改 200 安全天花板 | 单测 4 项覆盖三阶段 |
| ✅ **已实施** 工具执行超时（ToolDef.timeoutMs 缺省 60s，超时返回错误文本不拖循环） | Tianshu tool-pipeline 简化 | ToolRuntime.executeWithBudget | — |
| 上下文超限三分类 | cindy | LlmClientDefault 错误处理 | P1（长会话必需） |
| AutoReview 三态（unavailable→ask + 会话级一次性提示） | cindy | ASK 语义已在 ToolRuntime | P2（会话提示属 chat 面） |
| listChanged 自动失效 | solon-ai | reload() 手动 | P2 |
| MCP 子进程限额（pending≤32/请求上限/闲置回收） | cindy nodeRuntimeBroker | SDK 默认 | P2 加固 |
| AutoCompact fire-once / flush-before-compaction | cindy | 无长循环 | P2 |
| HarnessExtension 5 钩子 | soloncode | FlowInterceptor 已覆盖 DAG 拦截 | P3（多 agent 场景才需要） |
| 事件协议 18 类 | cindy | DiagnosisEvent 自有 | P3 参照 |

**Ability 层**

| 项 | 来源 | 判定 |
|---|---|---|
| Talent per-request 指令块 | solon-ai | **已吸收**（whenToUse 进 /api/tools；下一步进 agent system prompt 的能力说明块） |
| 插件 manifest（approval: auto\|each-call + receipt） | cindy | **P1**：`Ability.approval()` 缺省方法 → 自动生成 PermissionEngine 内置段（与 harness P0 同一件事） |
| TaskContract（objective/scope/constraints/successCriteria + regressionInventory） | Tianshu | **P1 for cortex**：AgentSpec 加 objective/successCriteria 字段——"agent 如何不跑偏"的核心，诊断管线的 PipelineContract+InvestStyleProfile 已是其静态子集 |
| Sensorium 6 维状态向量 + 信息素 | Tianshu | P2 for cortex：MetricEvent/coverage 是原料，cortex 阶段汇聚 |
| 交付门 + 75 监督 hook | Tianshu | P2：CompletenessGate 已是雏形 |
| Loop Engineering 6 基元 | soloncode | SchedulerModule（automations 雏形）+ AgentSpec/Bindings（State）已覆盖大半；P2 |
| 技能市场（installs/stars/verified/security-scan） | soloncode | P3：单机自用无分发；"verified/security-scan"思路 → MCP server 准入审核 |

**Tool 层**

| 项 | 来源 | 判定 |
|---|---|---|
| FunctionTool 三来源合一 | solon-ai | **已吸收**（ToolDef；本轮 chatWithTools 切换完成） |
| OpenAI strict schema（additionalProperties:false） | solon-ai | **P2 小值**：ToolDef schema 生成加一行，防 LLM 幻觉参数 |
| @ToolMapping 注解式注册 | solon-ai | P3（工具少，builder 够用） |
| returnDirect（结果直达不经 LLM） | solon-ai | P3（无消费者） |
| ghost 4 聚合工具 / list_tools+call_tool 渐进披露 | cindy | **不吸收**——与四阶段降级重复，且聚合入口正是 cindy 自己都要"禁 wildcard"的风险点 |

### 五·补5：存储层借鉴（cindy/soloncode 实读，2026-11-06）

探查结论先行：**cindy 是 SQLite 深度用户**（桌面端 147 个编号迁移文件 + FTS5 + sqlite-vec + 独立瘦身 worker），**soloncode 完全不用 SQL**（JSON/NDJSON 文件 + 原子写纪律）。对 free-harness（SQLite 单文件 + WAL）各自的借鉴点不同。

**cindy（SQLite 纪律的模板）**

| 实践 | 内容 | 我们的落点 |
|---|---|---|
| 迁移纪律 | `schema_version` + `migration_history(seq,file,content_hash)`；**迁移前物理备份**（`VACUUM INTO`），失败从备份恢复整文件；**先清旧备份再打新备份**（磁盘满→备份失败→启动被堵→清理代码不可达，2026 真实事故） | framework 已有 migration runner；补：迁移前自动备份 + 备份保留预算 `max(dbSize×1.5, 下限)`。freeway.db→harness.db 这类改名迁移应走同一流程 |
| PRAGMA 套装 | WAL + `foreign_keys=ON` + `synchronous=NORMAL` + `busy_timeout` + `temp_store=MEMORY` + `mmap_size=256M` + `cache_size=-64M`，启动 `PRAGMA optimize`（24h 定时）；**#3841：temp_store 会清 TEMP 触发器——pragma 必须集中一处先执行** | 我们经 URL 每连接应用（天然集中 ✓）；补 foreign_keys 与 optimize |
| ✅ **已实施** FTS5 派生索引 | 文件/正规表为真源，FTS 是**可重建的派生物**；count 校验不匹配即全量重建；**CJK 用 MATCH+LIKE 兜底**（unicode61 把连续中文当一个 token，MATCH 搜不到子串） | `DiagnosisSearchIndex`（2026-11-06）：写穿透 + count 校验重建 + `GET /api/diagnosis/search`；真库 99 行重建 136ms |
| 瘦身/保留 | 删除派生行→父行打 `cleared_at` 标记（UI 区分"清理过"和"缺失"）→ `VACUUM INTO` 校验后原子换入（2× 体积余量前置检查） | backtest_runs/历史表加保留策略（近期全量、旧的折叠摘要行）；整库瘦身个人平台暂不需要 |
| 版本化派生表 | vec 表 `_v1/_v2` 后缀 + 注册表并 存灰度切换，杜绝原地改写 | 因子/嵌入类派生表将来扩维时照抄 |

**soloncode（无 SQL 世界的写入纪律）**

| 实践 | 内容 | 我们的落点 |
|---|---|---|
| 原子写 | 一切 JSON 落盘 = tmp + `ATOMIC_MOVE`；secrets 另加 0600 + symlink 检查 | backfill progress.json / runtime 状态文件照抄（现直接 writeString） |
| **空快照不落盘** | "persistAll 以空内存快照落盘会清空 tasks.json"——加载未完成前禁止持久化 | 排查我们的启动持久化路径（progress.json / scheduler.json） |
| **陈旧缓存复活** | ndjson 文件是"内存缓存+文件"两层；直接截断文件后内存缓存把已删消息成批写回 | DiagnosisMemory/JobService 双层结构：删除必须先动内存再落文件，单一写入口 |
| 失败语义不对称 | 认证/配置损坏 fail-fast 中断启动；列表/展示数据坏行跳过 | 我们已暗合（LLM 输出 fail loudly / 新闻 best-effort）——成文为约定 |
| 启动孤儿清理 | tasks.json 里会话已删的条目启动时清掉 | backtest_runs 表的 job 清理、universe 里已退市代码 |
| 审计 JSONL 月分区 | append-only + 敏感键脱敏（password/token 永不落盘）+ 单坏行跳过 | backtest log.jsonl 按月分区（现在单文件无限追加） |

**逐账号分库（2026-11-06 已采纳实施，推翻本报告原判）**：用户拍板后照 cindy 模式落地——但**按数据域切而非整库切**：系统库（kline 770 万行/factor/universe/backtest_runs/accounts 注册表）共享，账号库 `accounts/{id}.db`（watchlist/holdings/trades/account_state）文件即隔离。cash 必须随账号库（与持仓同事务）。带走的 cindy 细节：迁移前 VACUUM INTO 备份→行数校验→删主库行、先 close 再 delete 文件（EBUSY）、id 路径穿越校验、关闭钩子统一收连接。原判"个人平台不需要"错在低估了多账户×多风格×将来多人的演化方向。soloncode 纯文件路线维持不抄。

**已实施（本批）**：`backtest_runs` 表（job 凭据跨重启、按策略过滤、指标列+结果文件指针——大 JSON 不进库）、freeway.db→harness.db 启动自动迁移（含 WAL/SHM 整组改名）。

### 五·补6：数据层再规划（agent 视角，2026-11-07 分析+实施）

**路由原则（判据 = 数据性质，写死在代码里）**：
- 结构化行情/财务 → 本地库→源 API 采集（web_search 永远做不了 OHLCV）
- 回测/评分/因子消费 → **只走本地**（可复现性红线——QFQ 事故教训）
- 实时报价 → 源 API 直连
- 叙事性信息（新闻/政策/公告/研报） → 本地缓存→源 API→web_search/fetch
- 一次性核验 → web_search+fetch（可沉淀 documents 知识层，规划中）

**数据特性分类与 polyglot 判定**（诚实版）：SQLite 家族 + 分文件覆盖全部需求；
两个触发条件才引入新引擎——回测扫描瓶颈 → DuckDB（列存）；语义检索需求 → sqlite-vec。
不为 polyglot 而 polyglot。

**所有权重构（核心，已实施）**：公共数据（可再生：行情/因子/财务/事件/覆盖账本/
股票目录）vs 用户数据（不可再生：账户/自选/持仓/成交/诊断历史/验证单/chat 记忆/
回测 runs）。判据 = 可再生性——备份只备用户区；公共区可打 data-pack 分发
（新装导入即用，规划中）。

**部署 layout**（`HARNESS_DATA_DIR` 可重定向，默认 ~/.free-harness）：
`shared/market.db`（公共库）+ `users/registry.db`（用户注册/账本/FTS）+
`users/{account}/account.db`（交易态）+ cache/ + diagnosis/ + outputs/ + runtime/。
程序区只放 bin+seeds（运行公共数据不进程序目录——升级纪律）。

**已实施清单**（A+B+C 全部完成，2026-11-07）：
`DataLayout`（路径单一真源，散落 user.home 全收口）；`DatabaseSplitMigration`
（通用 ATTACH 拆库：DDL+索引复制→INSERT SELECT→行数校验→旧库留档；实测抓出并
修复 DDL 表名残留与 Statement 游标关闭两 bug）；`UserDatabases` 管理器（registry.db）；
ChatMemory 落盘（tmp+ATOMIC_MOVE，userId→sessionId 索引重启续聊——原为纯内存重启
丢失，实测发现）；**`DocumentKnowledgeIndex`**（documents 表在 market.db——web_fetch
全文自动沉淀 + CJK FTS 检索 + url 去重刷新 + ⏳超龄标注；`search_documents` 工具入
web-research；DataSession 进 chat 绑定——有 code 时 deepen_data 解锁）。
阶段 C 端到端：chat 让 fetch baidu → 全文落 market.db → search_documents 命中 ✓
（实测还修复了 WebResearchAbility 丢 LlmTool schema 导致模型不知参数的真 bug）。

**阶段 D 已实施（2026-11-07）**：`DataPackService`（export 用 VACUUM INTO 自包含副本
+ import 自动备份 + WAL sidecar 清理 + ZIP Slip 防护；实测抓出旧 WAL 覆盖新 db 的
malformed 并修复）；`check_data` 工具入 quotes ability；`bin/free.sh` 进发行包。

**阶段 4 已实施（2026-11-07）**：`DIAGNOSIS_MODE=agent` opt-in 自由循环 +
token 预算闸（`DIAGNOSIS_TOKEN_BUDGET`）+ TaskContract 进 AgentSpec
（objective/successCriteria）。DAG 仍是默认——agent 模式只替换 manager 节点内部，
DAG 骨架（collect/gate/assumptions/observer/plan/trader/completeness/pm）照跑。
DataRouter 已代码化（2026-11-07）：`DataRouterAbility`（resolve_data +
request_collection 工具）——agent 先问路再取数，不再撞了"无数据"才回头；
意图分类器加数据/回测路由规则（不劫持进诊断流）。

### 诊股 agent 化（路线 B 阶段 1+2 已实施，2026-11-06）

骨架保留（DAG/SSE/预算/失败语义/键契约不动），关节 agent 化：
- **分析型 Ability**（`AnalysisAbility`）：7 角色分析师入能力池，whenToUse 声明"何时深挖"
- **ask_analyst**（orchestration）：manager 定向追问——原报告随行、限 3 次/诊股、
  SSE 合成节点 `ask_<role>`；实测 MiMo 自主发满 3 次（估值重估/政策概率/解禁核验），
  追问成果流入最终综合
- **阶段 3 已实施（2026-11-06）**：`InvalidationTracker`（data.db）——失效条件文本→验证单
  （解析中文价格动词 跌破/站上/突破…，多阈值取离场线优先，语义型存待复核）；
  `DiagnosisCloser` 诊断收尾自动建单 + 价格型自动建预警（fail-soft 不影响诊断）；
  `invalidation` Ability（list_invalidations/settle_invalidation，chat 工具面）+
  `GET /api/invalidations`；结案状态机 pending→invalidated|held|closed 单向。
  真实 MiMo 两单实测：600519 验证单+预警（发现并修复多阈值误取——4 条条件里取了
  批价 1800 而非离场线 1160，改按下行动阈取最高）；600036 NIM/不良率语义型+41 元离场线
- 后续阶段 4（DIAGNOSIS_MODE=agent 自由循环 opt-in + token 预算 + TaskContract）未做

### 回测框架的定位（2026-11-06 分析与实施）

概念表里 Harness 职责含"**实验**"——回测框架就是 Harness 的实验执行器：
- **机制** = `free-harness-backtest`（Engine/Broker/PortfolioManager/FillModel/DrawdownGuard/BacktestGuard），**策略本事** = `StrategyPlugin`（momentum/value/garp/aigu，与 Ability 同构）——模块边界不动，机制/策略分离与 Harness/Ability 分层同构
- **Job 化**（已实施）：`BacktestJobService` — `POST /api/backtest/jobs`(202+jobId) → `GET /jobs/{id}` → `DELETE`（仅 queued 可取消，running 无中断点）；同步端点 `/api/backtest/run` 保留（前端兼容）但与 job 共用同一执行构造。串行化仍由 `BacktestGuard` single-flight
- **标定**（已实施，还 CLI 删除的债）：`WeightCalibrationService` — 网格搜索（旋钮→取值，≤200 格，逐格设 sysprop→插件全新构造→跑回测→恢复），矩阵落盘 `outputs/backtest/calibration/{id}/matrix.json`。**QFQ 口径教训写进类注释**：结论只产自 KlineMarketDataAccess（QFQ 对齐路径），接 raw 直读即作废
- **agent 面**（已实施）：`backtest` Ability 四工具（submit_backtest / get_backtest_job / list_backtest_jobs / submit_calibration），autoAllow 放行（计算 job 无持仓副作用，资源竞争由 Guard 管）
- 实验闭环（cortex 阶段）：agent 调门禁参数 → 提交对照回测 → 读指标矩阵 → 建议保存——2026-11-01 人工 value 门禁复核的 agent 化

### 明确不重复建设（已吸收对照）

chat 工具循环（2026-11-06，chat= 第二个显式 Agent）· FunctionTool→ToolDef · ToolChain HITL 批量→HitlBatchGate · PermissionEngine 规则收敛→同名字类 · loop-guard→ToolLoopGuard（本轮经 ToolRuntime 接入运行时）· web 搜索链（Tianshu）→SearchChain · MCP client 三件套→McpClientProvider · 同名先注册者胜→AbilityRegistry · per-agent 视野收窄→AgentSpec.deniedTools（完整版 per-agent MCP 隔离仍 P3）。

## 六、推荐路线

```
阶段1 (1-2周): @AgentTool 注解 + ghost 网关 + 记忆四分类    ← 纯增量，不动 DAG
              （内脏接上神经接口：器官成为可被发现与调用的工具）
阶段2 (3-4周): cortex 节点（agent loop 内核）+ TaskContract + Sensorium
              ← 中枢三分区落地：调度=LLM 循环、状态=契约、监督=确定性预算熔断；
                DAG 降为可调用器官，light/full 变"预编排快速模式"
阶段3 (6-8周): 交付门 + 信息素 + 流派 Skill 化             ← 生态化
```

阶段 2 的交付物是一个可跑通的 `cortex` 节点 + 一个最小工具集（数据目录/查询 +
1-2 个器官调用），验收用同标的同日 A/B（DAG vs cortex），见下节红线 5-6。

### 总体可行性：高

1. **同栈红利** —— soloncode 证明 Java 8+ 完全能承载 agent 循环；
   free-harness 的护栏（并发闸门/限流/预算/InFlight）恰好是 Tianshu 式
   "确定性监督"的雏形，只差把"节点级检查"提升为"回合级监督"。
2. **双模式共存** —— 现有 DAG 不用拆。它变成 agent 的"快速预设"
   （light/full = 预编排策略），agent loop 是新增的"深度模式"。风险被隔离。
3. **评测基建已在** —— `scripts/pm_eval.py` + token 计量 + 历史往返测试，
   agent 模式的 A/B 对比（同标的同日：DAG vs agent）现在就能跑。

### 最大风险：成本不可预测性

固定 DAG 的 token 是确定值（~27 万/次），agent loop 是上不封顶的。
因此 **TurnBudget + 收敛检测不是可选项而是前置条件**：

- 阶段 2 的第一件事：预算熔断（复用 `DIAGNOSIS_TIMEOUT_MINUTES` 模式）
- 第二件事：才是循环本身
- 验收标准：同标的同日 A/B，agent 模式 token 不超过 DAG 模式 1.5 倍且决策熵不降

### 设计红线（从三项目提炼，实施时逐条对照）

1. 工具面恒定（ghost 模式）——工具 schema 版本内不变，变化反映在返回内容
2. 密钥/危险动作 Host 执行——agent 只持引用（cindy ghost 的安全边界）
3. digest 不自动注入——压缩沉淀可检索但不撑上下文（cindy 记忆）
4. 状态向量必须带质量标注——vacuous 真值会静音下游（Tianshu Sensorium）
5. 预算与收敛是前置条件——先熔断后循环（Tianshu TurnBudget）
6. 提示词前缀稳定优先——Tianshu 实测前缀缓存命中 99.3-99.6%，同批会话
   input 成本 ¥880→¥20；free-harness 组装 prompt 时稳定段（风格 lens/契约）在前，
   易变段（辩论历史）在后
