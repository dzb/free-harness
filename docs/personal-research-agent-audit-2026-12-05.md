# 个人投研 Agent 运行一致性审计

2026-12-05 · Free Harness 0.1.10 · [审计基线 c0424ac](https://github.com/dzb/free-harness/commit/c0424aceaa69a84da36832c18212bbbb2004ff14)

这次审计沿着三件日常工作检查系统：提一个有约束的研究问题，按当时可得的材料作判断，一段时间后回查判断和盈亏。最该先修的三处都有能改变研究结论的反例。

| 研究者做什么 | 固定输入的实际输出 | 首先应保护的结果 |
| --- | --- | --- |
| 比较两家公司的经营现金流 | 明确给两只股票并要求只列差异，分类结果只剩第一只。含“回测”的双股问题走另一条分支。 | 原问题、标的和限制一直保留到执行与回显。见 01–04。 |
| 事后复盘判断 | 个股从 100 到 105，本应记为 +5%。次一自然日有 110 的收盘时，复盘以 110 起算得到 −4.55%。即使沪深 300 专表有行情，基准也可能取零。 | 当时可得的价格、基准来源、收益单位能独立验算。见 06、20。 |
| 看组合并比较策略 | 同一组合只拆分买入批次，样例日收益从 0% 变为 −3.33%。同一次 +10% 冲击落入两段重叠回测窗口，汇总为 21%。 | 持仓记账形式和窗口切分均不能改变同一段经济事实。见 16、19。 |

本报告记录 **25 项发现（15 项 P1、5 项 P2、5 项 P3）**。编号沿用初稿，便于 PR 讨论。P1 表示在给定条件下会改变研究任务、证据表述、账户记录或数值判断。P2 表示影响可追溯性、资源控制或特定模式的输出解释。P3 为 2026-12-05 P1/P2 修复后复核出的残余观察，影响较轻或属于明确的策略取舍。优先级按后果评估，发生频率需要生产运行数据。

## 范围与证据

审阅覆盖 Web、TUI 和 HTTP 的相关入口，以及它们依赖的聊天、诊断、记忆、简报、行情、财报、账户和回测代码。固定源码链接都指向本文开头的基线提交。

| 验证方式 | 本次实际覆盖 |
| --- | --- |
| 源码与现有测试走读 | 对照入口、生产装配、状态读写及消费者。02、03 的跨入口行为依据调用链。04 的 PM 样例来自仓库受控模型测试，该测试不估计线上发生率。 |
| 隔离组件验证 | 用仓库原 Java 类或方法，给模型、行情、存储或框架提供最小替身，观察意图分类、审批分发、超时、价格条件、收益转换、模拟成交、加仓计数和参数传递。财报修订和预警覆盖使用内存 SQLite 执行生产 SQL。16 的日收益、17 的保存和结案、18 的运行器摘要按聊天调用方式传入详情存储和 20 的统计方法均做了组件回放。19 执行原命令入口，回测 HTTP 使用替身。 |
| 工程检查 | 本地通过 `bash scripts/check-structure.sh`。用仓库的 `frontend-source-hash.mjs` 重算，前端源码哈希和打包清单一致。 |
| 验证边界 | 本地 Java 21，项目需要 JDK 25 和 jeno 0.3.7。未在本地运行完整后端、前端测试或使用真实模型、行情源和账户的端到端流程。数值是构造样本。未使用个人持仓或对外发送预警。 |

有几处设计值得保留。正式 DAG 对关键节点失败有终止判断，并在写决策记忆前执行。普通历史读取区分快速与正式诊断。回测把预热期订单丢弃，正常待成交单取下一交易日开盘价，拿不到成交价便过滤该单。审批存储有原子消费，适合继续承载幂等性。以下建议可以沿用这些机制。 [DiagnosisGraph L956–973](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisGraph.java#L956-L973) · [JsonlDiagnosisStore L380–406](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/JsonlDiagnosisStore.java#L380-L406) · [BacktestPipeline L92–131](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L92-L131) · [ChatHitlStore L113–143](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatHitlStore.java#L113-L143)

## 从问题到诊断

### 01 · P1 · 多标的比较被改成单票诊断

**观察。** 对原分类器输入“比较 600519 和 000858 的经营现金流，只给差异”，返回 `DIAGNOSIS`、置信度 0.9、唯一代码 600519。提取器只返回第一个匹配，随后对提取出的代码检查是否为六位数字，整句话也就通过了“裸代码”条件。聊天分流把分类结果送往单票处理器。新跑快速 PM 时，用户轮被重建为“请开始分析 600519”，可带附件，未传比较对象、指标和格式。两个对照也运行了：只发“600519”仍进诊股，比较同样两股的“回测结果”因更早的规则进普通聊天。 [IntentClassifier L85–125](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/IntentClassifier.java#L85-L125) · [IntentClassifier L203–210](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/IntentClassifier.java#L203-L210) · [ChatAgent L298–306](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L298-L306) · [PmLoopDiagnosis L212–230](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/PmLoopDiagnosis.java#L212-L230)

**修复与验收。** 对整条输入识别裸代码，把问题、全部标的、指标、输出要求和截止时间保留到执行层。重放以上三例，再测“只用截至指定日期的公告解释一项变化”。在发送给执行器的任务和最终回答处检查双股、现金流口径及截止日。单票快捷诊断和明确的回测请求各自保留原入口。

### 02 · P1 · 同日追问、新附件和账户风格可能复用旧答案

**观察。** 普通诊股先用固定的 `trend`（动量风格别名）查当日正式报告。命中时立即回显，文件尚未读取、个人风格尚未加载。未命中才用个人风格和账户启动可复用的快速诊断。第二层缓存检查最近条目的日期、成功状态和指纹。指纹已有模型、提示版本、模式、轮数和风格，缺少附件与账户，若干数据输入只取各自最新日期。因而在仍为当日最近匹配结果的条件下，两份不同附件或两个同风格账户可能取得同一结论。聊天明确升级“深度诊断”时还会固定传 `momentum`。正式 SSE 入口先取走一次性附件，再检查缓存，命中后用原引用重试也取不回这份材料。 [ChatAgent L329–373](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L329-L373) · [JsonlDiagnosisStore L401–427](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/JsonlDiagnosisStore.java#L401-L427) · [InvestStyleProfile L109–115](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/InvestStyleProfile.java#L109-L115) · [DiagnosisRunService L99–130](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/diagnosis/DiagnosisRunService.java#L99-L130) · [DiagnosisRunService L139–154](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/diagnosis/DiagnosisRunService.java#L139-L154) · [DiagnosisFingerprint L75–96](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisFingerprint.java#L75-L96) · [DiagnosisFingerprint L165–179](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisFingerprint.java#L165-L179) · [JsonlDiagnosisStore L460–475](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/JsonlDiagnosisStore.java#L460-L475) · [ChatAgent L425–445](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L425-L445) · [DiagnosisHandlers L94–110](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/diagnosis/handler/DiagnosisHandlers.java#L94-L110)

**修复与验收。** 给“查看已有报告”和“带新材料重做”独立语义。后一入口将实际使用的风格、附件摘要、影响分析的账户上下文和数据版本纳入匹配，并为重试保留附件。先放一份当日动量正式报告，再用价值风格和新公告发起分析。另在空正式历史下用同风格 A/B 账户、内容相反的两份公告调用快速入口。核对结果使用的材料与账户，完全相同的请求可复用并指出报告来源。

### 03 · P1 · 界面上的当前账户和 Agent 操作的账户可以不同

**观察。** Web 选择器保存 `activeId`，聊天请求发送浏览器生成的用户 ID 和会话 ID。服务端再把用户映射到账户。持仓和自选读写工具固定使用 `DEFAULT_ID`，风险工具可显式传账户，会话简报按绑定账户读，定时简报按默认账户读。切换到 B 后询问持仓或添加自选，可能读写默认账户。即使页面显示默认账户，浏览器生成的用户 ID 通常另有对应账户，刚添加到默认账户的自选也可能缺席本次会话简报。简报显式指定代码时直接使用这些代码。本例针对“我的自选”。 [account.ts L8–20](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-frontend/src/stores/account.ts#L8-L20) · [ChatPanel.vue L263–267](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-frontend/src/components/chat/ChatPanel.vue#L263-L267) · [ChatPanel.vue L510–515](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-frontend/src/components/chat/ChatPanel.vue#L510-L515) · [SessionConsolidator L59–63](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/SessionConsolidator.java#L59-L63) · [PortfolioAbility L105–119](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L105-L119) · [PortfolioAbility L171–206](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L171-L206) · [PortfolioAbility L272–282](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L272-L282) · [BriefAbility L144–167](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/research/BriefAbility.java#L144-L167) · [ResearchScheduleRunner L141–155](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/scheduler/ResearchScheduleRunner.java#L141-L155)

**修复与验收。** 分别传递用户、会话和投资账户，让回执显示实际作用账户。定时任务保存其配置所属账户。给 A、B 放入互斥的自选和持仓，从 B 页面询问持仓、加一个自选，再从同一会话及 B 的定时简报回读。验收只在 B 的自选出现这笔写入，持仓查询和自动简报各自列出属于 B 的标的。

TUI 聊天使用 `local` 用户，服务端将其映射到默认账户，可与 Web 会话的账户上下文对照。 [TuiMain L567–575](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/tui/TuiMain.java#L567-L575) · [ChatAgent L57–60](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L57-L60) · [SessionConsolidator L59–63](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/SessionConsolidator.java#L59-L63)

### 04 · P1 · 联网失败仍可标“已核验”，快速 PM 可接受无来源的仓位

**观察。** 普通聊天生成回答时，任何被记入 `toolsUsed` 的 `web_` 名称都足以追加“以上信息已经联网核验”。关闭联网时工具依然列出。调用失败也会进入名单。隔离验证中，未配置搜索密钥、所有后端均无结果这两种文本还被旧式状态分类器判为 OK。快速 PM 的提示要求至少查证一次。运行器却可直接接受无工具调用的回答，复核只在可疑工具循环触发，完整性检查主要看计划、假设、失效条件和仓位是否填齐。项目自带测试以空工具面、空基础数据、模拟模型自称“三处数据交叉印证”，接受 BUY、置信度 72、仓位 15% 且未降级。生产可有附件或内置数据，此例证明出口接受无可追溯来源的结果。 [ChatAgent L710–730](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L710-L730) · [WebResearchAbility L37–50](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-infra/src/main/java/com/jujin/harness/infra/web/WebResearchAbility.java#L37-L50) · [WebToolsService L154–180](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-infra/src/main/java/com/jujin/harness/infra/web/WebToolsService.java#L154-L180) · [AgentRunner L581–594](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java#L581-L594) · [AgentRunner L718–739](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java#L718-L739) · [AgentRunner L491–501](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java#L491-L501) · [PmLoopDiagnosis L124–129](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/PmLoopDiagnosis.java#L124-L129) · [PmLoopDiagnosis L324–347](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/PmLoopDiagnosis.java#L324-L347) · [PmLoopDiagnosisTest L25–69](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/test/java/com/jujin/harness/diagnosis/PmLoopDiagnosisTest.java#L25-L69)

**修复与验收。** 将来源关联到可核对的具体主张，记录工具状态、来源标识、发布时间或观测日和支持片段。有效附件与本地行情也计入。无来源的方向或仓位显示证据缺口。用断网、空搜索结果、本地有效公告、两个来源冲突四例检查用户看到的措辞、来源和仓位依据。一次成功访问不能给整份报告的所有主张背书。

### 05 · P1 · 用户批准之后，账户偏好可能没有写入，刷新也难以接续

**观察。** 聊天先解析工具，再补入账户供运行器使用。挂起时保存的是最初那套工具。批准后执行旧工具，`user/feedback` 记忆缺账户会提前返回。同一条偏好在两套绑定下实际写入 0 次和 1 次。若续跑给出回答，回执前缀仍可写“已按你的批准执行”。另一路走读发现，普通聊天会写会话历史，审批响应由独立 HTTP 处理器返回，前端仅将它追加到内存。刷新时只从历史重建角色、文本和时间，可能丢失待处理卡片或批准后的最终答复。现有原子领取会挡住双击。重启后执行上下文丢失也有明确提示。 [ChatAgent L562–586](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L562-L586) · [ChatAgent L645–671](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L645-L671) · [MemoryAbility L99–118](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-infra/src/main/java/com/jujin/harness/infra/memory/MemoryAbility.java#L99-L118) · [ChatAgent L847–861](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L847-L861) · [ChatAgent L873–900](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L873-L900) · [ChatAgent L268–275](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L268-L275) · [ChatHandlers L395–409](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/handler/ChatHandlers.java#L395-L409) · [ChatPanel.vue L369–388](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-frontend/src/components/chat/ChatPanel.vue#L369-L388) · [ChatPanel.vue L699–705](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-frontend/src/components/chat/ChatPanel.vue#L699-L705)

**修复与验收。** 挂起时保存受批准的参数、目标账户和调用标识，用相同上下文执行。根据实际写入结果生成回执并持久化。以“记住我的风险偏好”分别测批准、拒绝、双击、批准前刷新和批准后刷新，验收原账户只能读到一次通过批准的偏好，且历史可读回最终状态。重启后按产品约定恢复或明确要求重新发起。

## 从结论到复盘、预警和组合

### 06 · P1 · 决策复盘可能算反个股收益、漏掉基准涨幅，再放大写入经验的损益

**观察。** 复盘取决策日后一个自然日及之前的最后收盘，这个自然日有行情时会用到未来价格。按生产取价方法，给决策日、次日和复盘日收盘 100、110、105，复盘以 110 起算得到 −4.55%，按决策日收盘起算应为 +5.00%。去掉次日行情，起点恢复为 100。沪深 300 的常规采集器把 `SH000300` 写入指数专表 `kline_index`。复盘却以 `000300` 查个股库，找不到时把基准收益设为 0。在模拟指数专表中放入同三日收盘 100、100、102，取价方法仍给出零基准。按同日起点，基准应涨 2%，个股超额应为 +3 个百分点。 [DiagnosisGraph L171–188](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisGraph.java#L171-L188) · [DiagnosisGraph L194–220](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisGraph.java#L194-L220) · [KLineStore L241–247](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/KLineStore.java#L241-L247) · [IndexCode L25–26](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/IndexCode.java#L25-L26) · [IndexKLineCollector L87–93](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/collector/IndexKLineCollector.java#L87-L93) · [IndexKLineStore L24–36](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/IndexKLineStore.java#L24-L36)

另一个误差发生在经验提炼。记忆写入带百分号的收益字符串，提炼器去掉百分号后按小数阈值判定，再乘 100 写给模型。用生产转换方法验证，在已复盘并有反思的 BUY 样本中，−0.5% 会跨过 3% 的矛盾阈值，模型输入写成 −50.0%。影响的是后续复用的研究经验。 [DiagnosisMemory L163–175](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/memory/DiagnosisMemory.java#L163-L175) · [ExperienceLoop L96–110](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/experience/ExperienceLoop.java#L96-L110) · [ExperienceLoop L121–150](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/experience/ExperienceLoop.java#L121-L150)

**修复与验收。** 为决策约定可用价格时点或成交假设，按同一交易窗口读个股和指数专表。基准缺失时标未知。回放上述三日行情，分别删去次日个股、整段指数，检查原始收益、基准和超额。持久化收益记录单位，只在展示时转百分数。用 −0.5%、−5% 连同旧格式记录从写入回放到提炼输入，标出需重算的历史经验。

### 07 · P1 · 财务指标和连续多日条件会被当成一次股价穿越

**观察。** 失效条件解析抓“低于/跌破/高于”等动词后的数字，货币单位可省略。真实解析方法把“毛利率低于 20%”变成股价低于 20，把“连续两日收盘跌破 10 元”变成一次低于 10。结算只检查近 14 天最后一根收盘，并可在到期时写入 `held`。中途穿越后反弹或近期报价陈旧时，都可能写出过度确定的裁决。误判失效还能进入记忆和通知。 [InvalidationLedger L103–137](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/InvalidationLedger.java#L103-L137) · [ExperienceLoop L187–211](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/experience/ExperienceLoop.java#L187-L211) · [ExperienceLoop L236–281](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/experience/ExperienceLoop.java#L236-L281)

**修复与验收。** 让可自动结算的条件携带指标、单位、方向、阈值、观察窗口和连续性。复杂语言或覆盖不足时保持待复核。成对测试“股价低于 20 元”和“毛利率低于 20%”，再测只跌破一天、连续两天、盘中或休市缺值、到期前跌破后收回。每张已结算票都应能回到支持裁决的原始观测。14 天完全无行情是对照，此时实现会继续等待。有旧收盘和窗口覆盖完整是两个不同条件。

### 08 · P1 · 非默认账户的诊断会改写默认账户的同票手动提醒

**观察。** 正式 DAG 收尾时为价格型失效条件建立预警，收尾接口没有账户参数，预警服务转入默认账户。账户库按股票代码存一行提醒，同代码写入会改掉方向和阈值并重置触发状态。用生产建表和写入 SQL 给默认账户设两条手动提醒：甲下穿 95、乙下穿 70。诊断再写甲上穿 120 后，库内甲只剩上穿 120，乙仍为下穿 70。其他账户有独立数据库。用户在非默认账户发起诊断时，自动预警落入默认账户，恰好已有同票提醒才发生覆盖。原有失效验证单另行保存。 [DiagnosisGraph L971–980](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisGraph.java#L971-L980) · [DiagnosisClosureService L40–54](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisClosureService.java#L40-L54) · [AlertService L63–69](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/service/AlertService.java#L63-L69) · [AccountDbManager L204–210](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/db/AccountDbManager.java#L204-L210) · [AccountStore L461–470](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/AccountStore.java#L461-L470)

**修复与验收。** 从诊断一路传递账户，为提醒分配独立 ID，保留来源和可选验证单 ID。两个账户分别为同一股票设手动提醒，再从非默认账户创建两张不同验证单并重试一次。核对每条提醒的账户、触发方向和开关，重试同一验证单只生成一条自动提醒。

### 09 · P1 · 虚拟账户按目标仓位买进，按研究评级记账，同日可卖数量随之算错

**观察。** 正式 DAG 允许 `UNDERWEIGHT` 携带最高 10% 的目标仓位。成交服务按目标市值和持仓之差买卖，交易行却写模型评级。T+1 只累加标作 BUY/OVERWEIGHT 的当日成交。用原成交服务和隔离账户执行两笔订单，初始现金 100,000 元、空仓、报价 10 元。`UNDERWEIGHT / 5%` 实际买 500 股，余 94,994.95 元，记录为 UNDERWEIGHT。同日传入 `SELL / 0%` 又卖出 500 股，余 99,987.40 元。HTTP 正式执行先要求新算的完整诊断和有效现价。重复同日同配置请求通常会命中缓存并返回 409。经该入口触发第二笔，还需另一份新算的有效结论。验证范围是成交服务和入口代码，影响本地虚拟账本与复盘。 [DiagnosisGraph L543–558](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisGraph.java#L543-L558) · [PortfolioHandlers L193–205](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/portfolio/handler/PortfolioHandlers.java#L193-L205) · [PortfolioHandlers L212–229](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/portfolio/handler/PortfolioHandlers.java#L212-L229) · [AccountTradingService L139–179](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/portfolio/AccountTradingService.java#L139-L179) · [AccountTradingService L250–262](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/portfolio/AccountTradingService.java#L250-L262) · [AccountTradingService L363–373](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/portfolio/AccountTradingService.java#L363-L373)

**修复与验收。** 分存研究评级、目标权重、成交方向和研究结论标识。对“减持但目标高于现仓”，产品可拒绝指令或按目标调仓，成交回执、现金和可卖数量应符合选定规则。T+1 按账户、代码、日期和实际买入量查全量记录，移除最近 500 笔窗口的影响。复测上述两笔和次日卖出的对照，并保留缓存命中拒单的测试。

## 从历史数据到策略实验

### 10 · P1 · 同一季报更正会改写历史时点可见的数据

**观察。** 财报主键只有股票和报告期，同季更正会覆盖旧行，历史查询按公告日截断时已无法读到旧版本。在内存 SQLite 执行生产 SQL，某季 EPS 1 于 4 月 20 日公告，5 月 1 日能查到 1，8 月 20 日更正为 2。采用更正日期后，重放 5 月 1 日会缺少该季度，若还有更早季报就只能读到更早期。若更正行沿用原公告日，重放同日会提前读到 2。未被更正的报告期仍可正常保留。 [FundamentalsStore L49–69](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L49-L69) · [FundamentalsStore L119–126](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L119-L126) · [FundamentalsStore L185–194](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java#L185-L194) · [FactorEngine L174–181](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L174-L181)

**修复与验收。** 逐版本保存报告期、该版本实际可用时间、来源及版本标识，回测选截止日已可见的最后版本。用同一报告期两次披露和一个无更正季度验收，重跑 5 月和 9 月应分别读到 1 和 2，其余季度结果稳定。只有当前版本的旧样本须标注历史覆盖。股票池还有独立的样本选择问题：部分候选入口仍枚举当前股票清单，已有成员快照和覆盖标记可用于分别披露候选、财报、行情覆盖。 [StockInfoIndex L173–195](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/service/StockInfoIndex.java#L173-L195) · [ScoringSignalProvider L435–450](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/ScoringSignalProvider.java#L435-L450) · [UniverseHistoryStore L119–137](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/UniverseHistoryStore.java#L119-L137)

### 11 · P1 · 历史成交用了前复权绝对价，估值工具也没有完成声明的送转折算

**观察。** 回测在下一交易日取开盘，常规行情适配器返回前复权价，组合用该价乘实际股数、检查现金并扣费。同一历史开盘原价 20 元、后来拆股后前复权为 10 元。单独给原组合、撮合和费用类传入这两种价格，现金 1,500 元、申请 100 股，20 元时买不到一手，10 元时成交 100 股、余 498.75 元。适配器与回测入口经过源码追踪，数字来自成交组件对照。估值因子还可能用前复权价除以不同股本口径的 EPS。 [KLineMarketDataAccess L131–145](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L131-L145) · [KLineMarketDataAccess L280–286](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-strategy/src/main/java/com/jujin/harness/strategy/adapter/KLineMarketDataAccess.java#L280-L286) · [AdjustmentFactorStore L327–333](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/AdjustmentFactorStore.java#L327-L333) · [BacktestPipeline L110–130](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-backtest/src/main/java/com/jujin/harness/backtest/engine/BacktestPipeline.java#L110-L130) · [BacktestPortfolio L314–335](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L314-L335) · [FactorEngine L130–134](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L130-L134) · [FactorEngine L172–181](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-strategy/src/main/java/com/jujin/harness/strategy/FactorEngine.java#L172-L181)

估值历史工具对 EPS 和每股净资产（BPS）的送转折算另有可独立验证的错误。代码用 `factor.signum() > 1` 决定是否折算，符号值最大为 1，折算不会发生。给生产方法输入历史 BPS 9 元、披露后连续两次每股送一股，仍得 9 元，按最新股本应为 9 ÷ 2 ÷ 2 = 2.25 元。只改条件也不够，当前扩股系数相加会算成 9 ÷ 3 = 3 元。工具在 TTM 样本充足时会告诉用户已校正送转摊薄。 [ValuationService L138–144](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/service/ValuationService.java#L138-L144) · [ValuationService L188–199](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/service/ValuationService.java#L188-L199) · [ValuationService L203–218](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/service/ValuationService.java#L203-L218)

**修复与验收。** 为交易原价、信号价和估值分母分别注明基准，让公司行动调整持仓股数和现金。给定同一交易日志，追加未来送转后，此前的成交资格、股数和现金应一致。对一笔、连续两笔和零笔送转分别校验 EPS、BPS 与对应的 PE、PB，再验证跨除权日持仓的价值衔接。

### 12 · P1 · 标定网格的参数标签和策略实际读取的门槛可以不同

**复核结果。** 标定器逐格改 JVM 属性后调用同一插件的 `createStrategy()`。价值插件在构造时已经保存 `ValueParams`。同一插件依次请求 `value.entryValueMin=45`、`55`，用生产插件和参数类记录向新策略传递的门槛，实测为 45、45。第二格重新构造默认参数的对照值为 55。策略在 `value.entryPct=0` 时采用这个绝对分门槛，开启分位门时则采用分位值。本次对照能定位参数传递错误，未运行全市场选股或实测收益差。提案写入要求候选格有指标，允许缺基线。 [ParameterCalibrationService L173–185](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/backtest/ParameterCalibrationService.java#L173-L185) · [ParameterCalibrationService L216–229](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/backtest/ParameterCalibrationService.java#L216-L229) · [ValuePlugin L27–48](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-strategy/src/main/java/com/jujin/harness/strategy/value/ValuePlugin.java#L27-L48) · [ValueTradeParams L52–58](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-strategy/src/main/java/com/jujin/harness/strategy/value/ValueTradeParams.java#L52-L58) · [ValueStrategy L714–725](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-strategy/src/main/java/com/jujin/harness/strategy/value/ValueStrategy.java#L714-L725) · [BacktestAbility L249–269](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/backtest/BacktestAbility.java#L249-L269)

**关联的查询故障。** 异步提交和后台标定各按当前毫秒生成一次 ID。若跨毫秒，进程内 `getReport(提交 ID)` 可凭内存映射找到结果。按该 ID 直接读磁盘的实验工具可能找不到相应文件，重启后内存映射也会消失。 [ParameterCalibrationService L104–130](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/backtest/ParameterCalibrationService.java#L104-L130) · [ParameterCalibrationService L159–162](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/backtest/ParameterCalibrationService.java#L159-L162) · [ParameterCalibrationService L207–212](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/backtest/ParameterCalibrationService.java#L207-L212) · [BacktestAbility L180–211](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/backtest/BacktestAbility.java#L180-L211)

**修复与验收。** 一次分配实验 ID 并贯穿提交、执行和读取，每格传入不可变的有效参数，记录有效门槛、样本版本和对照值。固定 `value.entryPct=0`，令某标的价值分为 50、其他门槛均满足，分别断言有效门槛为 45/55 及该标的一次入选、一次落选。用测试时钟让提交与执行跨毫秒，并在服务重启后用提交 ID 读回矩阵。缺对照时只能记录探索结果，不能据此声称调整改善收益。

### 13 · P1 · 加仓计数重置，组合可突破设定的次数上限

**复核结果。** 盈利金字塔按持仓 `addCount` 与 `addMax` 决定是否继续发单。成交后新建持仓对象，只在初始值上加一。独立样本设置 `addMax=2`、初始持仓 100 股，采用满足盈利和间隔要求的递增行情，资金和单票额度充足。生产组合与撮合类实际成交 1、2、4 手，持仓变为 200、400、800 股，每次加仓后计数均为 1。随后生成的加 8 手指令尚未成交。执行端仍独立检查现金和单票上限，实际能成交的规模取决于这两项约束。 [BacktestPortfolio L229–253](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L229-L253) · [BacktestPortfolio L480–506](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L480-L506) · [Position L49–64](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-backtest/src/main/java/com/jujin/harness/backtest/execution/Position.java#L49-L64) · [Position L90–96](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-backtest/src/main/java/com/jujin/harness/backtest/execution/Position.java#L90-L96)

**修复与验收。** 每个成功增仓成交继承旧计数并累加，部分减仓保留计数，全部退出后再次独立建仓从零开始。对同一价格路径连续执行生成、成交和次日估值，检查两次加仓之后持仓为 400 股且没有第三单。再用额度不足样本校验未成交不增加计数。已有 `Position` 快照拷贝保留计数，可用于核对其余更新路径。 [Position L77–86](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-backtest/src/main/java/com/jujin/harness/backtest/execution/Position.java#L77-L86) · [BacktestPortfolio L413–429](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-backtest/src/main/java/com/jujin/harness/backtest/portfolio/BacktestPortfolio.java#L413-L429)

### 14 · P1 · 最新滚动盈利转负后，估值历史仍会给出正的当前 PE

**观察。** `get_valuation_history` 会计算包含负值的滚动四季每股收益（TTM EPS），取“当前”EPS 时却向前寻找最后一个正值。给生产序列计算和选值方法输入 2024 年四个报告期累计 EPS 1、2、3、4，2025 年一季报为 −5，得到先后两个 TTM 值 4、−2。现价 20 元时，当前 PE 计算取旧值 4，得正的 5.00。触发条件是现价有效，并且历史上有正 TTM。若全部非正则返回空，最新一期为正时取值正常。此处涉及估值历史工具。单独报价工具有自己的取值路径。 [QuotesAbility L214–226](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/QuotesAbility.java#L214-L226) · [ValuationService L94–105](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/service/ValuationService.java#L94-L105) · [ValuationService L174–188](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/service/ValuationService.java#L174-L188) · [ValuationService L222–229](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/service/ValuationService.java#L222-L229)

**修复与验收。** 当前盈利取截止日已披露的最新 TTM，零或负值时标明盈利状态和 PE 不适用，同时展示报告期。历史正 PE 分位可独立计算，披露其样本期和有效样本数。用转亏、全期亏损、扭亏和缺报四组输入，检查工具输出的当前指标与历史分位各自的口径。

## 持续运行与研究体验

### 15 · P2 · 慢模型直接作答时，可以越过整轮时限并被记作正常答复

原运行器设 20 毫秒预算，模型替身延迟 120 毫秒后直接回答，实测约 129 毫秒才返回 `ANSWERED`。期限主要在步骤之间检查，工具批次用尽预算后仍可再调一次模型收尾。普通聊天生产配置为 8 轮、15 分钟，快速 PM 为 10 轮、10 分钟。20 毫秒是组件试验值，正式 DAG 另有控制。 [AgentRunner L470–501](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java#L470-L501) · [AgentRunner L609–610](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java#L609-L610) · [AgentRunner L625–652](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java#L625-L652) · [ChatAgent L693–707](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L693-L707) · [PmLoopDiagnosis L49–52](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/PmLoopDiagnosis.java#L49-L52) · [PmLoopDiagnosis L205–209](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/PmLoopDiagnosis.java#L205-L209)

**修复与验收。** 将同一截止时间传到并发排队、模型流和收尾，在返回结果时检查是否超时。用可控的慢模型、持续吐 token 的长流和耗尽预算的工具批次，验证停止原因、取消后资源释放、已取证的部分结果能否回读。

### 16 · P1 · 相同股票分几批买入，会改变组合集中度和历史风险

**观察。** 风险工具直接取得账户库的 FIFO 持仓批次，逐批算权重和集中度。计算组合日收益时又按股票代码存权重，同代码后一个批次覆盖前一个。组合各 50% 持有甲、乙，甲当日涨 10%、乙跌 10%。调用生产日收益方法，两只各一批时收益 0%。将甲分为两批各 25%，其余输入相同，得到 −3.33%。按同一函数链的集中度公式，HHI 的中间值也从 0.500 变成 0.375，工具保留两位小数，分别为 0.50、0.38。两个账户的股票暴露完全相同，结果却取决于记账批次。该日收益还用于计算 60 日波动率和最大回撤。 [PortfolioAbility L55–61](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L55-L61) · [AccountStore L489–496](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/store/AccountStore.java#L489-L496) · [PortfolioAbility L296–311](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L296-L311) · [PortfolioAbility L330–365](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L330-L365) · [PortfolioAbility L369–394](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L369-L394) · [PortfolioAbility L419–421](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L419-L421)

**修复与验收。** 在计算权重前按股票汇总份额和市值，保留批次用于成本核对。用上述组合拆批、合批、调换批次顺序，核对集中度、日收益、波动率和回撤的一致性。现金和缺价是另一项口径：现有测试把集中度定义在股票部分，缺报价的批次按零市值处理，日收益不足两天时波动率返回 0。分别标明股票部分、含现金账户与估值覆盖率，样本不足时显示原因。 [PortfolioRiskTest L31–55](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/test/java/com/jujin/harness/market/ability/PortfolioRiskTest.java#L31-L55) · [PortfolioAbility L311–319](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L311-L319) · [PortfolioAbility L346–365](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L346-L365) · [PortfolioAbility L393–404](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-market/src/main/java/com/jujin/harness/market/ability/PortfolioAbility.java#L393-L404)

### 17 · P2 · 普通更新可能清空论点的失效条件并重新激活已结案条目

`thesis_save` 对外提供保存或更新，只要求代码。给原保存、结案方法提供内存记录，首版写入失效条件“EPS < 0”，结案得到第 2 版并保留条件。仅用代码和目标价 20 再保存，第 3 版为 active，条件已空。旧版仍在历史记录，查询和简报主要展示最新版。 [ResearchAbility L92–126](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/ability/ResearchAbility.java#L92-L126) · [ThesisStore L41–67](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/ThesisStore.java#L41-L67) · [BriefAbility L249–275](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/research/BriefAbility.java#L249-L275)

**修复与验收。** 定义部分更新、整份替换和重开的语义。普通更新继承省略字段及创建时间，显式清空应可表示。验收只改目标价及给结案条目补注释，从简报分别回读当前状态、反证和失效条件。

### 18 · P2 · 普通聊天拿到长工具结果后，历史记录缺少可回查的原文

**复核结果。** 一次工具调用中，模型可收到完整结果，运行器却只把前 200 个字符和省略号写入轨迹。普通聊天随后把这段摘要当作原文送给详情存储。存储只接收超过 2,000 字符的内容，因此该路径给不出详情引用。用原运行器和详情存储拼接这两个环节，工具返回 3,010 字符，末尾放来源标记。模型当轮读到全文，轨迹 201 字符，按聊天调用方式得到空引用，直接保存相同全文则能读回末尾标记。现有存储测试覆盖后一条对照。网页抓取可另存知识库，但重新搜索无法确认用户当轮依据的具体版本。 [AgentRunner L548–558](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java#L548-L558) · [AgentRunner L581–585](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java#L581-L585) · [ChatAgent L739–748](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L739-L748) · [ChatBlockStore L43–54](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatBlockStore.java#L43-L54) · [ChatBlockModelTest L110–121](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/test/java/com/jujin/harness/app/chat/ChatBlockModelTest.java#L110-L121) · [ChatHandlers L439–465](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-app/src/main/java/com/jujin/harness/app/chat/handler/ChatHandlers.java#L439-L465) · [WebToolsService L187–195](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-infra/src/main/java/com/jujin/harness/infra/web/WebToolsService.java#L187-L195)

**修复与验收。** 在工具成功产出结果时保存与调用关联的来源片段或受长度限制的快照，将同一引用传给历史接口与界面。交互摘要继续精简。让用户查询一份关键数字和披露日期都在末尾的长公告，通过正常聊天入口保存、刷新并在离线状态重新打开。验收原会话可定位相同数字、日期与资料版本，另一会话无法用该引用读取。

### 19 · P2 · 重叠回测窗口的复合收益会重复计算同一日的行情

**复核结果。** 滚动评估脚本允许步长小于窗口长度，每窗独立运行并从结果取累计收益 `metrics.totalReturn`。摘要连乘所有成功窗口，写入 `compoundedReturnAcrossWindows`。只替换 HTTP 回测调用，保留原命令入口、窗口切分与汇总，在 1 月 8–12 日安排唯一冲击：10 日上涨 10%，其他日期收益为零。3 日窗、步长 3 的对照得到 [10%, 0%]，摘要为 10%。只把步长改为 2，窗口 8–10 日、10–12 日都计入同一次上涨，摘要为 21%。窗口各自的收益仍然有效。该字段是窗口总收益的连乘，不能当作此期间一个组合的累计收益。发生失败时，脚本另有失败计数与非零退出码，但仍输出成功窗的部分连乘。 [walk_forward.py L42–53](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/scripts/walk_forward.py#L42-L53) · [walk_forward.py L91–101](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/scripts/walk_forward.py#L91-L101) · [walk_forward.py L129–166](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/scripts/walk_forward.py#L129-L166) · [walk_forward.py L168–174](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/scripts/walk_forward.py#L168-L174)

**修复与验收。** 滚动窗保留每窗收益与分布。只有明确的非重叠、连续且完整的再投资假设才输出期间复合收益。若需要跨重叠窗口的实际策略曲线，应先定义每个交易日采用哪一组信号及如何衔接头寸。以上两组样本在 [离线证据脚本](audit-replay-2026-12-05.py) 中可重跑，验收重叠窗不再报告 21% 为期间收益，并检查失败窗、非覆盖区间和末尾短窗的标注。

### 20 · P2 · 正式 PM 看到的“历史校准”会把下跌的 HOLD 记为成功，也无法累计同风格历次决策

**复核结果。** 诊断记忆按股票和风格保留当前条目。下一次诊断把它换成新的待复盘记录，单独保留的是反思文本。校准统计遍历这个映射，排除待复盘条目。正常写入下，同票同风格的可见样本至多一条。有收益值的 HOLD 无论涨跌都计入胜场，SELL 遇下跌也计胜。提示却把胜率称为“实际区间收益为正的比例”，并要求正式 PM 据此调整本次置信度。按原统计和提示方法，五次同键写入只剩末笔时，若它是置信度 80 的 HOLD、实际收益 −20%，会显示累计 1 次、准确率 100%、校准误差 20%，同时声称正收益比例为 100%。正式报告另有历史账本，这里追踪的是 PM 实际读取的校准输入。 [MemoryFileIO L41–53](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/memory/MemoryFileIO.java#L41-L53) · [DiagnosisMemory L96–112](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/memory/DiagnosisMemory.java#L96-L112) · [DiagnosisMemory L478–503](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/memory/DiagnosisMemory.java#L478-L503) · [DiagnosisMemory L512–526](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/memory/DiagnosisMemory.java#L512-L526) · [DiagnosisGraph L597–604](https://github.com/dzb/free-harness/blob/c0424aceaa69a84da36832c18212bbbb2004ff14/free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/DiagnosisGraph.java#L597-L604)

**修复与验收。** 每次决策以独立标识保存并匹配到期结果，保留尚未结算的样本数。分开统计方向判断、持有相对既定基准的结果和实际正收益。在展示置信度校准前，明确预测的事件、观察期和样本量。用同票同风格连续五笔、末笔 HOLD 下跌以及 SELL 下跌的对照，验证记录没有被覆盖，文本中正收益比例与实际收益符号一致，少量样本明确显示数量。

## P3 残余观察（2026-12-05 修复后复核）

以下 5 项是在 P1/P2 修复落地后，对当前 `main` 源码逐项复核并完成处置的 P3 观察。它们不推翻前文 P1/P2 结论，影响面小于 P2。

| 编号 | 观察 | 确认 | 修复状态 |
| --- | --- | --- | --- |
| 21 | 同日无附件、仅切换账户仍会回显同一份正式诊断 | 真 | 已修复 `53f88e5e` |
| 22 | 成交方向已写实际 BUY/SELL，但研究评级未单独落库 | 真 | 已修复 `b382d3a9` |
| 23 | 墙钟只修正返回标签，不取消已发出的模型调用 | 真 | 已修复 `46f72409`（调用方限时并取消 worker；底层传输若不响应中断仍可能延迟释放） |
| 24 | 因子覆盖允许窗口内 5 个交易日缺口 | 真 | 已修复 `aafb77e2`（逐日覆盖，无容差） |
| 25 | 宇宙快照回退阈值固定为 7 天 | 真 | 已修复 `ab90ae79`（按当前上市/退市状态选择） |

**复核结论（2026-12-05）：** 5 项全部逐项核验，无遗漏。#21–#25 均已修复并有回归/代码证据。复核方式为全量 `jeno test`（1603 通过）、结构检查，以及审计复验脚本两项 `PASS`；P3 修复没有引入新的未登记项。

**闭环证据：** `ChatSpecTest`（#21 三态）、`AccountTradingServiceTest`（#22 评级分存）、`AgentRunnerTest`（#23 慢模型超时）、`KLineStoreTest`（#24 逐日覆盖）、`StockInfoIndexTest`（#25 上市状态）。五项均已写入对应提交，当前 `main` 无未闭环 P3。


### 21 · P3 · 同日无附件、仅切换账户仍复用正式报告

**确认。** 真。`ChatAgent.handleDiagnosis` 只在 `attachments` 非空时跳过同日正式报告；无附件时仍执行 `loadToday(code, market, "trend")`，该查询没有账户或当前样式参数。账户 B 对同一代码发起普通诊股时，可能先看到账户 A 当天生成的正式报告。 [ChatAgent L353–355](https://github.com/dzb/free-harness/blob/9fadfa82/free-harness-app/src/main/java/com/jujin/harness/app/chat/ChatAgent.java#L353-L355)

**修复与复核。** 已抽成 `shouldReuseSameDayReport(hasNewMaterial, explicitAccount)`：有新材料或显式账户都不复用；Web POST/SSE 均带显式账户，TUI 无账户仍保留回显。`ChatSpecTest` 覆盖三态。**原验收转为回归项：** A、B 两账户同日问同一代码，B 不再看到 A 的报告。

**影响与验收。** 原修复方案要求为报告增加账户/样式可见性键，或仅在“无账户上下文且无新材料”时回显；当前采用后者。

### 22 · P3 · 研究评级未与成交方向分存

**确认。** 真。`AccountTradingService` 现在把买入/卖出动作写成 `BUY`/`SELL`，解决了 T+1 方向判断；但 `Trade` 记录只保留实际方向、目标仓位和文字理由，原研究评级（如 `UNDERWEIGHT`）不再有独立字段。 [AccountTradingService L159](https://github.com/dzb/free-harness/blob/9fadfa82/free-harness-app/src/main/java/com/jujin/harness/app/portfolio/AccountTradingService.java#L159) · [AccountTradingService L177](https://github.com/dzb/free-harness/blob/9fadfa82/free-harness-app/src/main/java/com/jujin/harness/app/portfolio/AccountTradingService.java#L177)

**修复与复核。** `portfolio_trades` 已增加 `research_decision`，实际 `BUY`/`SELL` 与研究评级分存；旧库由 `AccountDbManager` 自动补列；API 回执同时返回 `trade` 与研究评级。`AccountTradingServiceTest` 覆盖 `UNDERWEIGHT / 5% → BUY` 的记录。**原验收转为回归项：** 研究评级、目标仓位和实际方向可同时回读。

**影响与验收。** 交易回执已能同时表达研究评级、目标仓位和实际动作。

### 23 · P3 · 墙钟只修正返回标签，不取消在途模型调用

**确认。** 真。`AgentRunner` 在 `llm.turn()` 返回后才检查 deadline，超时回答会标为 `BUDGET_EXHAUSTED`，但已发出的 HTTP/流式调用没有取消信号。慢模型仍可能长时间占用线程和连接。 [AgentRunner L503–505](https://github.com/dzb/free-harness/blob/9fadfa82/free-harness-agent/src/main/java/com/jujin/harness/agent/runner/AgentRunner.java#L503-L505)

**修复与复核。** `AgentRunner.callTurn` 将单轮模型调用放入虚拟线程，按剩余 deadline `Future.get`；超时 `cancel(true)` 并返回 `BUDGET_EXHAUSTED`，调用方不再等待迟到回答。`AgentRunnerTest` 的慢模型用例覆盖该路径。底层 HTTP 若忽略中断，daemon worker 仍可能延迟释放，已在状态表注明。**原验收转为回归项：** 超时报告原因、取消 worker；连接释放取决于传输实现。

**影响与验收。** 原修复方案要求把 deadline 传入 LLM 流/HTTP 请求并支持取消；当前在 AgentRunner 层完成限时取消。

### 24 · P3 · 因子覆盖允许窗口内 5 个交易日缺口

**确认。** 真。覆盖判定使用 `fDays >= Math.max(1, kDays - 5)`，窗口内最多 5 个交易日没有因子仍算覆盖；极端停牌或因子源对齐差异可能被高估为完整。 [KLineStore L383](https://github.com/dzb/free-harness/blob/9fadfa82/free-harness-market/src/main/java/com/jujin/harness/market/store/KLineStore.java#L383)

**修复与复核。** `KLineStore.factorCoverage` 已改为 `fDays >= kDays`，移除 5 日容差；窗口内任何缺失交易日都会使该股成为 PARTIAL。`KLineStoreTest` 覆盖零因子与逐日齐全两种情况。**原验收转为回归项：** 长停牌/因子缺口股票必须显示 PARTIAL。

**影响与验收。** 原口径的 5 日容差已移除；仍建议后续增加 `coveredDays/totalDays` 和最大连续缺口明细。

### 25 · P3 · 宇宙快照回退阈值固定为 7 天

**确认。** 真。`shouldFallbackToCurrent` 仅在 `asOf` 为今天/昨天且快照早于 `asOf - 7 天` 时回退当前索引；1–7 天的旧快照仍用于实时评分，期间新上市或退市股票可能短暂缺失/残留。 [StockInfoIndex L195](https://github.com/dzb/free-harness/blob/9fadfa82/free-harness-market/src/main/java/com/jujin/harness/market/service/StockInfoIndex.java#L195)

**修复。** 已改为实时/准实时 asOf 直接使用当前索引的上市状态：新上市股票纳入、已退市股票不复活；只有当前索引不可用时才退回历史快照。历史 asOf 仍只使用历史快照。 [StockInfoIndex L195](https://github.com/dzb/free-harness/blob/ab90ae79/free-harness-market/src/main/java/com/jujin/harness/market/service/StockInfoIndex.java#L195)

**影响与验收。** 7 天是避免频繁切换的策略阈值，不是数据完整性证明。验收：构造 5 天旧快照并加入一只新代码，评分结果应显式提示“快照落后 N 天”，或按产品配置回退当前索引。

## 改造顺序与验收

| 顺序 | 要交付的变化 | 可让维护者判定完成的样例 |
| --- | --- | --- |
| 先修研究入口和证据回执（01–05、18） | 同一任务保留原问、标的集合、所选账户、时点、附件及来源。批准回执持久化实际写入结果。 | A、B 放互斥自选。切到 B，附更正公告比较两股现金流。重开会话仍能定位公告末尾的来源。再让系统记住 B 的风险偏好，重复批准后 B 只写入一条，A 的记录保持原值。 |
| 同时校正复盘与组合计算（06–09、14、16、20） | 按决策时点读取两套行情，分别记录原始收益、超额、评级与成交方向。按证券汇总风险，按可解释的决策样本校准。 | 股价 100→105、指数 100→102 时应为 +5%、+2%、+3 个百分点。移走指数，超额应显示未知。同一持仓拆批前后收益、集中度和回撤一致。 |
| 再恢复历史实验的可重现性（10–13、19） | 固定数据版本、股本基准、候选范围、实际策略参数与成交日志。每窗保留其覆盖日期。 | 五月的研究在八月修订后仍能读回五月可见的 EPS。评分门槛 45 和 55 的绝对模式筛选应纳入和剔除评分 50 的同一标的。重叠窗口保留各窗结果并说明能否合成一条曲线。 |
| 让长期跟踪可接续（15、17） | 用同一个截止时间结束模型与工具运行，保留终态和每版论点。 | 模型超时后能读回中止状态。给已结案论点只补一个目标价，刷新后仍能读到结案状态和原失效条件。 |

历史数据应区分能重算的记录和源版本已经丢失的记录。前者可利用原始材料重放，后者应保留原记录并标明缺失的时点或版本。个人投研的下一轮评测可从四个可核查的量开始：原问所列标的是否全部进入执行、关键数值能否回到当时的来源、跨账户误写次数、同一输入重放的数值差异。再结合完成同一研究任务所用的时间和模型调用数，评估增加推理轮次的收益。

## 复验与三轮修订

在仓库根目录运行 [离线复验脚本](./audit-replay-2026-12-05.py)。需要 Python 3.9 及以上和标准库。脚本读取生产财报 SQL，调用原滚动回测脚本的命令入口，仅为该入口替换外部回测请求。

```sh
python3 docs/audit-replay-2026-12-05.py
```

基线 `c0424ac` 实跑得到两个 `MISMATCH`，退出码为 **1**。2026-12-05 复核后，脚本已适配当前 `fin_data_versions` schema：披露更正路径为 `PASS`（同一公告日的更正无法在无入库时间时排序，脚本按当前 schema 的已知限制记录）。P2 #19 修复后，重叠或存在缺口的窗口不再输出跨窗复合收益，`rolling_returns` 为 `PASS`；当前两项均成立，退出码 **0**。脚本退出码 2 表示源码、夹具或控制组不足以得出结论。报告里其他验收场景供修复后执行。

| 轮次 | 据此修改的结论 |
| --- | --- |
| 第一轮 · 反查入口和反例 | 收窄多股意图命中的条件、区分两层缓存，补入次一自然日缺行情的对照。将模拟成交服务的两笔成交与 HTTP 的 409 拦截分别表述，标定只报告插件实际传入的门槛。 |
| 第二轮 · 用固定样本验证业务口径 | 定位沪深 300 读错存储、送转股调整分支不可达，将批次拆分会改变收益的第 16 项升为 P1。新增第 18–20 项，覆盖会话证据回读、重叠回测和写入 PM 提示的校准统计。 |
| 第三轮 · 核对声明和验收 | 给入口走读、组件回放和现有测试注明边界，区分股票部分与账户总净值。补入可执行脚本、失败退出码、金额与单位对照，并按个人研究任务安排修复和验收。 |
